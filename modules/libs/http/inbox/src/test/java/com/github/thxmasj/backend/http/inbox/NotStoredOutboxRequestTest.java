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
import com.github.thxmasj.backend.transport.outbox.AtMostOnceWithRollbackDispatcher;
import com.github.thxmasj.backend.transport.outbox.DispatchContext;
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
import reactor.core.publisher.Mono;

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
        .inflightTimeout(Duration.ofMillis(500))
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

  static final EventType<Void, Void> OrderPlaced = EventType.of("Order placed", UUID.fromString("2f8c4a1e-7b3d-4e95-a6c0-d1e9b5f3a748"));
  static final EventType<Void, Void> OrderDue = EventType.of("Order due", UUID.fromString("a6d2e8f4-0c7b-4a19-b3e5-f9c1d7a2b864"));
  static final EventType<Void, Void> OrderChecked = EventType.of("Order checked", UUID.fromString("d1b7f3a9-4e2c-4d80-9a6f-c5e3b1d8f027"));

  /// A stored order, which checks itself later, by a delayed trigger, with a slow request which isn't stored
  static final EntityType Order = EntityType.of("Order", UUID.fromString("6c0e4a8d-2b9f-4f71-8d35-b7a1e9c3f560"), NotStoredOutboxRequestTest::orderTransitions);

  private static Map<State, List<TransitionModel<?, ?>>> orderTransitions() {
    return Map.of(
      Begin, List.of(
          onEvent(OrderPlaced).to(States.Fetching)
              .assembleInput()
              .trigger(OrderDue).after(_ -> Duration.ofHours(1))
              .output()
      ),
      States.Fetching, List.of(
          onEvent(OrderDue).toSelf()
              .assembleInput()
              .trigger(CheckOrder.requestDispatched()).with(_ -> HttpRequest.<Void>create(GET, URI.create("http://localhost:1/check")))
              .on(CheckOrder).identifiedBy(newEntityId())
              .output(),
          onEvent(OrderChecked).to(States.Shown).output()
      ),
      States.Shown, List.of()
    );
  }

  static final AtMostOnce.NotStored<HttpRequest<Void>> CheckOrder = HttpOutbox.atMostOnce()
      .requestPayloadType(DataType.none())
      .responsePayloadType(DataType.none())
      .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
      .inflightTimeout(Duration.ofMinutes(1))
      .processType(Order)
      .onNotSent(OrderChecked)
      .onMissingResponse(OrderChecked)
      .onInvalidResponseRejection(OrderChecked)
      .onInvalidResponseUnknown(OrderChecked)
      .contentParser(_ -> valid(null))
      .onSuccess(OrderChecked)
      .onFailure(OrderChecked)
      .isAccepted(r -> r.statusCode() == 200)
      .isRejected(r -> r.statusCode() >= 400)
      .isRejectedByInvalidResponse(r -> r.t1().statusCode() >= 400)
      .notStored()
      .build("CheckOrder", UUID.fromString("f3a9c5e1-8d4b-4c27-b0f6-e2d8a4c6b193"));

  /// The slow request is dispatched in a session of its own, by the delayed trigger, so the response timeout of the
  /// listener plays no part in it
  @Test
  public void aSlowRequestNotStoredDispatchedInASessionOfItsOwnIsNotRefused() {
    var orders = HttpInbox.of(List.of(HttpInboxRequest
        .matching(m -> m.requestLine().matches("POST .*/orders"))
        .noContent()
        .notStored()
        .process(OrderPlaced, Order, newEntity())
        .build("PlaceOrder", UUID.fromString("8e4b0d6f-3a1c-4b58-9f27-c6d2e0a8f415"))));
    var machine = Init.stateMachine(UUID.randomUUID().toString(), orders.entityTypes());
    assertThat(EntityType.reachable(orders.entityTypes())).contains(CheckOrder);
    new NettyHttpServer(machine, orders, Duration.ofSeconds(5));
  }

  static final EventType<Void, Void> BookingRequested = EventType.of("Booking requested", UUID.fromString("4b8e2c6a-1d9f-4a73-b5e0-c7f3a1d9e842"));
  static final EventType<Void, Void> BookingAnswered = EventType.of("Booking answered", UUID.fromString("e7c3a9f5-2b1d-4e86-9a40-d8b6f2c4a137"));
  static final EventType<Void, Void> BookingReleased = EventType.of("Booking released", UUID.fromString("1f5d9b3e-7a2c-4c68-8e14-a3f7d1b5c926"));

  /// A stored booking, which reserves with a stored request in the session of the request booking it, and audits the
  /// release with a slow request which isn't stored, if the reservation is ever rolled back, in a later session
  static final EntityType Booking = EntityType.of("Booking", UUID.fromString("6a0c4e8b-3f7d-4d29-b1e5-c9a3f7d1b284"), NotStoredOutboxRequestTest::bookingTransitions);

  private static Map<State, List<TransitionModel<?, ?>>> bookingTransitions() {
    return Map.of(
        Begin, List.of(
            onEvent(BookingRequested).to(States.Fetching)
                .assemble(DispatchContext::of)
                .trigger(Reserve.requestDispatched()).withReactive(d -> Reserve.input(d, null)).on(Reserve.outbox()).identifiedBy(newEntityId())
                .output()
        ),
        States.Fetching, List.of(
            onEvent(BookingAnswered).to(States.Shown).output(),
            onEvent(BookingReleased).toSelf()
                .assembleInput()
                .trigger(AuditRelease.requestDispatched()).with(_ -> HttpRequest.<Void>create(GET, URI.create("http://localhost:1/audit")))
                .on(AuditRelease).identifiedBy(newEntityId())
                .output()
        ),
        States.Shown, List.of()
    );
  }

  static final AtMostOnceWithRollbackDispatcher<Void, HttpRequest<Void>, Void> Reserve = AtMostOnceWithRollbackDispatcher.of(
      HttpOutbox.atMostOnce()
          .requestPayloadType(DataType.none())
          .responsePayloadType(DataType.none())
          .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
          .inflightTimeout(Duration.ofMillis(500))
          .processType(Booking)
          .onNotSent(BookingAnswered)
          .onMissingResponse(BookingAnswered)
          .onInvalidResponseRejection(BookingAnswered)
          .onInvalidResponseUnknown(BookingAnswered)
          .contentParser(_ -> valid(null))
          .onSuccess(BookingAnswered)
          .onFailure(BookingAnswered)
          .isAccepted(r -> r.statusCode() == 200)
          .isRejected(r -> r.statusCode() >= 400)
          .isRejectedByInvalidResponse(r -> r.t1().statusCode() >= 400)
          .rollbackOnAcceptedOutbox(HttpOutbox.atLeastOnce()
              .requestPayloadType(DataType.none())
              .responsePayloadType(DataType.none())
              .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
              .processType(Booking)
              .contentParser(_ -> valid(null))
              .onSuccess(BookingReleased)
              .isAccepted(r -> r.statusCode() == 200)
              .isFailureTransient(r -> r.statusCode() >= 500)
              .isRejectedByInvalidResponse(r -> r.t1().statusCode() >= 400)
              .isFailureByInvalidResponseTransient(_ -> false)
              .isAttemptAvailable(_ -> false)
              .backoffAlgorithm(_ -> Duration.ofSeconds(10))
              .build("Release", UUID.fromString("c8e2a6f0-4b9d-4e37-a1c5-d3f9b7e1a462"))
          )
          .build("Reserve", UUID.fromString("b2e6a0c4-9d3f-4b17-a5c8-f1d7e3b9a650")),
      (Void _) -> HttpRequest.<Void>create(GET, URI.create("http://localhost:1/reserve")),
      (_, d) -> Mono.just(HttpRequest.<Void>create(GET, URI.create("http://localhost:1/release")))
  );

  static final AtMostOnce.NotStored<HttpRequest<Void>> AuditRelease = HttpOutbox.atMostOnce()
      .requestPayloadType(DataType.none())
      .responsePayloadType(DataType.none())
      .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
      .inflightTimeout(Duration.ofMinutes(1))
      .processType(Booking)
      .onNotSent(BookingAnswered)
      .onMissingResponse(BookingAnswered)
      .onInvalidResponseRejection(BookingAnswered)
      .onInvalidResponseUnknown(BookingAnswered)
      .contentParser(_ -> valid(null))
      .onSuccess(BookingAnswered)
      .onFailure(BookingAnswered)
      .isAccepted(r -> r.statusCode() == 200)
      .isRejected(r -> r.statusCode() >= 400)
      .isRejectedByInvalidResponse(r -> r.t1().statusCode() >= 400)
      .notStored()
      .build("AuditRelease", UUID.fromString("9d3f7b1e-5a2c-4c86-b0e4-a6c2e8f4d175"));

  /// Only the outcomes of the stored request's action are processed in the session of the request, in the state its
  /// transition leads to, not the rollback it may have later, so the slow request the rollback leads to plays no part
  @Test
  public void aSlowRequestNotStoredWhichOnlyARollbackLaterLeadsToIsNotRefused() {
    var bookings = HttpInbox.of(List.of(HttpInboxRequest
        .matching(m -> m.requestLine().matches("POST .*/bookings"))
        .noContent()
        .notStored()
        .process(BookingRequested, Booking, newEntity())
        .build("Book", UUID.fromString("3e7a1c5f-9b4d-4f28-8c06-e2a8d4b6f913"))));
    var machine = Init.stateMachine(UUID.randomUUID().toString(), bookings.entityTypes());
    assertThat(EntityType.reachable(bookings.entityTypes())).contains(AuditRelease);
    new NettyHttpServer(machine, bookings, Duration.ofSeconds(5));
  }

  @Test
  public void aListenerWhoseResponseTimeoutIsntLongerThanTheInflightTimeoutIsRefused() {
    assertThatThrownBy(() -> new NettyHttpServer(stateMachine, inbox, Duration.ofMillis(500)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("FetchArticle")
        .hasMessageContaining("response timeout");
  }
}
