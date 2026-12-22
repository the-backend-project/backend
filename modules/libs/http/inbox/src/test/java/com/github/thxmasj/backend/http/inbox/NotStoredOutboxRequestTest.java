package com.github.thxmasj.backend.http.inbox;

import static com.github.thxmasj.backend.core.EntityType.Begin;
import static com.github.thxmasj.backend.core.EntitySelector.entityIdFromSession;
import static com.github.thxmasj.backend.core.EntitySelector.newEntityId;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static com.github.thxmasj.backend.core.Tuples.tuple;
import static com.github.thxmasj.backend.core.Validated.valid;
import static com.github.thxmasj.backend.http.HttpRequest.Method.GET;
import static com.github.thxmasj.backend.http.inbox.HttpInbox.FailedRequestCompleted;
import static com.github.thxmasj.backend.http.inbox.HttpInbox.Request;
import static com.github.thxmasj.backend.http.inbox.HttpInbox.RequestCompleted;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequest.newEntity;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.State;
import com.github.thxmasj.backend.core.StateMachine;
import com.github.thxmasj.backend.core.TransitionModel;
import com.github.thxmasj.backend.core.test.Init;
import com.github.thxmasj.backend.http.Headers;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpResponse;
import com.github.thxmasj.backend.http.inbox.HttpServer.Listening;
import com.github.thxmasj.backend.http.outbox.HttpOutbox;
import com.github.thxmasj.backend.http.outbox.NettyHttpClient;
import com.github.thxmasj.backend.http.outbox.NettyHttpClientBuilder;
import com.github.thxmasj.backend.transport.outbox.AtMostOnce;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/// A page view which stores nothing at all: an inbox request which isn't stored, whose process, an entity type which
/// isn't stored, fetches what the page shows with an outbox request which isn't stored, and responds from its
/// callbacks, in the session of the request
public class NotStoredOutboxRequestTest {

  enum States implements State {Fetching, Shown}

  static final EventType<Void, Void> ArticleViewed = EventType.of("Article viewed", UUID.fromString("0b5e8f2a-6c1d-4a37-9e84-d2f7a3c6b190"));
  static final EventType<String, String> ArticleFetched = EventType.of("Article fetched", UUID.fromString("7d3a1c9e-2f6b-4e58-a0d4-b8e5c2f7a613"), DataType.string());
  static final EventType<Void, Void> ArticleUnavailable = EventType.of("Article unavailable", UUID.fromString("c4f9e2b7-1a8d-4c63-b5e0-a9d3f6c2e847"));

  static HttpServer server;
  static AtMostOnce.NotStored<HttpRequest<Void>> FetchArticle;
  static final EntityType.NotStored Article = EntityType.notStored(
      "Article",
      UUID.fromString("e8a2d6c1-3f9b-4d75-8c04-f1b7e3a9d256"),
      NotStoredOutboxRequestTest::articleTransitions
  );
  static final HttpInboxRequest<Void> ViewArticle = HttpInboxRequest
      .matching(m -> m.requestLine().matches("GET .*/articles/.*"))
      .noContent()
      .notStored()
      .process(ArticleViewed, Article, newEntity())
      .build("ViewArticle", UUID.fromString("5a7c3e1f-9b2d-4f86-a4e0-c3d8b6f1e925"));

  private static Map<State, List<TransitionModel<?, ?>>> articleTransitions() {
    return Map.of(
        Begin, List.of(
            onEvent(ArticleViewed).to(States.Fetching)
                .assembleInput()
                .trigger(FetchArticle.requestDispatched()).with(_ -> HttpRequest.create(
                    GET,
                    URI.create("http://localhost:" + server.getAddress().getPort() + "/markdown/" + path.get())
                ))
                .on(FetchArticle).identifiedBy(newEntityId())
                .output()
        ),
        States.Fetching, List.of(
            onEvent(ArticleFetched).to(States.Shown)
                .assemble(c -> tuple(c.input(), c.eventReference()))
                .trigger(RequestCompleted).with(d -> tuple("<html>" + d.t1() + "</html>", d.t2())).on(Request).identifiedBy(entityIdFromSession())
                .output(d -> d.t1().t1()),
            onEvent(ArticleUnavailable).to(States.Shown)
                .assemble(c -> c.eventReference())
                .trigger(FailedRequestCompleted).with(r -> tuple("Article unavailable", r)).on(Request).identifiedBy(entityIdFromSession())
                .output()
        ),
        States.Shown, List.of()
    );
  }

  /// The path of the Markdown the next view fetches, which the server answers in time, or too late
  static final AtomicReference<String> path = new AtomicReference<>("fast");

  private static String schema;
  private static StateMachine stateMachine;
  private static HttpInbox inbox;

  @BeforeAll
  public static void setUp() throws IOException {
    // A thread for each request, as one the server delays mustn't hold up those of the other tests
    server = HttpServer.create(new InetSocketAddress(0), 0);
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.start();
    server.createContext("/markdown/fast", exchange -> {
      byte[] body = "# Hello".getBytes();
      exchange.sendResponseHeaders(200, body.length);
      exchange.getResponseBody().write(body);
      exchange.close();
    });
    Init.addDelayContext(server, "/markdown/slow", Duration.ofSeconds(3));
    FetchArticle = HttpOutbox.atMostOnce()
        .requestPayloadType(DataType.none())
        .responsePayloadType(DataType.string())
        .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
        .inflightTimeout(Duration.ofSeconds(2))
        .processType(Article)
        .onNotSent(ArticleUnavailable)
        .onMissingResponse(ArticleUnavailable)
        .onInvalidResponseRejection(ArticleUnavailable)
        .onInvalidResponseUnknown(ArticleUnavailable)
        .contentParser(response -> valid(new String(response.body())))
        .onSuccess(ArticleFetched, HttpResponse::body)
        .onFailure(ArticleUnavailable)
        .isAccepted(r -> r.statusCode() == 200)
        .isRejected(r -> r.statusCode() >= 400)
        .isRejectedByInvalidResponse(r -> r.t1().statusCode() >= 400)
        .notStored()
        .build("FetchArticle", UUID.fromString("9e1b4d7a-5c2f-4a86-b3e9-d6a0c8f2e571"));
    schema = UUID.randomUUID().toString();
    inbox = HttpInbox.of(List.of(ViewArticle));
    stateMachine = Init.stateMachine(schema, inbox.entityTypes());
  }

  private static HttpResponse<byte[]> view(NettyHttpServer inboxServer) throws IOException {
    Listening listener = inboxServer.listen(0);
    try {
      return new NettyHttpClient(new NettyHttpClientBuilder().build())
          .exchange(new HttpRequest<>(
              GET,
              URI.create("http://localhost:" + listener.port() + "/articles/" + UUID.randomUUID()),
              Headers.of(),
              null
          ), Duration.ofSeconds(10))
          .block(Duration.ofSeconds(10));
    } finally {
      listener.close();
    }
  }

  /// The rows of the table of the schema
  private static List<UUID> rows(String table) {
    return Init.client().sql("SELECT EntityId FROM \"" + schema + "\".\"" + table + "\"")
        .name("Test.Rows")
        .map(row -> row.get("EntityId", UUID.class))
        .all()
        .collectList()
        .block();
  }

  private static void assertNothingIsStored() {
    for (String table : List.of("Entity", "Event", "IndexEvent", "IdEvent", "DelayedTrigger"))
      assertThat(rows(table)).as(table).isEmpty();
  }

  @Test
  public void aViewFetchingWhatItShowsWithARequestNotStoredStoresNothing() throws IOException {
    path.set("fast");
    HttpResponse<byte[]> response = view(new NettyHttpServer(stateMachine, inbox, Duration.ofSeconds(5)));
    assertEquals(201, response.statusCode());
    assertThat(new String(response.body())).contains("<html># Hello</html>");
    assertNothingIsStored();
  }

  /// The inflight timeout of the request is shorter than the response timeout, so the process answers before the
  /// listener answers 504 Gateway Timeout
  @Test
  public void aViewWhoseFetchTimesOutIsAnsweredByTheProcess() throws IOException {
    path.set("slow");
    HttpResponse<byte[]> response = view(new NettyHttpServer(stateMachine, inbox, Duration.ofSeconds(5)));
    assertThat(response.statusCode()).isNotEqualTo(504).isGreaterThanOrEqualTo(500);
    assertThat(new String(response.body())).contains("Article unavailable");
    assertNothingIsStored();
  }

  @Test
  public void aListenerWhoseResponseTimeoutIsntLongerThanTheInflightTimeoutIsRefused() {
    assertThatThrownBy(() -> new NettyHttpServer(stateMachine, inbox, Duration.ofMillis(500)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("FetchArticle")
        .hasMessageContaining("response timeout");
  }

  /// The inflight timeout of 2 s leaves less than the margin of 1 s before a response timeout of 2.5 s
  @Test
  public void aListenerWhoseResponseTimeoutLeavesLessThanASecondAfterTheInflightTimeoutIsRefused() {
    assertThatThrownBy(() -> new NettyHttpServer(stateMachine, inbox, Duration.ofMillis(2500)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("FetchArticle")
        .hasMessageContaining("at least PT1S before the response timeout");
    new NettyHttpServer(stateMachine, inbox, Duration.ofSeconds(3));
  }
}
