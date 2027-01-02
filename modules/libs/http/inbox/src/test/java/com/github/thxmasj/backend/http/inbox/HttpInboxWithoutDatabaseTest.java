package com.github.thxmasj.backend.http.inbox;

import static com.github.thxmasj.backend.core.EntitySelector.entityIdFromSession;
import static com.github.thxmasj.backend.core.EntityType.Begin;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static com.github.thxmasj.backend.core.Tuples.tuple;
import static com.github.thxmasj.backend.core.Validated.valid;
import static com.github.thxmasj.backend.http.HttpRequest.Method.GET;
import static com.github.thxmasj.backend.http.HttpRequest.Method.PUT;
import static com.github.thxmasj.backend.http.inbox.HttpInbox.Request;
import static com.github.thxmasj.backend.http.inbox.HttpInbox.RequestCompleted;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequest.newEntity;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequest.parseMessageId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.State;
import com.github.thxmasj.backend.core.StateMachine;
import com.github.thxmasj.backend.core.TransitionModel;
import com.github.thxmasj.backend.core.TransitionModelBuilder.TransitionContext;
import com.github.thxmasj.backend.http.Headers;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpResponse;
import com.github.thxmasj.backend.http.inbox.HttpServer.Listening;
import com.github.thxmasj.backend.http.outbox.NettyHttpClient;
import com.github.thxmasj.backend.http.outbox.NettyHttpClientBuilder;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/// An inbox whose requests store nothing, run by a state machine without a database
public class HttpInboxWithoutDatabaseTest {

  enum States implements State { Served }

  static final EventType<Void, Void> ArticleRequested = EventType.of("Article requested", UUID.fromString("0e4a7c2d-9b1f-4d36-8a5e-c3f7b9d1e201"));

  /// An article, of the session only, which answers the request for it
  static final EntityType.NotStored Article = EntityType.notStored("Article", UUID.fromString("0e4a7c2d-9b1f-4d36-8a5e-c3f7b9d1e202"), () -> Map.<State, List<TransitionModel<?, ?>>>of(
      Begin, List.of(
          onEvent(ArticleRequested).to(States.Served)
              .assemble(TransitionContext::eventReference)
              .trigger(RequestCompleted).with(reference -> tuple("Hello from the article", reference)).on(Request).identifiedBy(entityIdFromSession())
              .output()
      ),
      States.Served, List.of()
  ));

  static final EventType<String, String> TagsReceived = EventType.of("Tags received", UUID.fromString("0e4a7c2d-9b1f-4d36-8a5e-c3f7b9d1e205"), DataType.string());

  static final ResponseEventType<String> TagsTold = new ResponseEventType<>("Tags told", UUID.fromString("0e4a7c2d-9b1f-4d36-8a5e-c3f7b9d1e206"), DataType.string());

  /// The values of the header `X-Tag` of a request, of the session only, which answers it with them
  static final EntityType.NotStored Tags = EntityType.notStored("Tags", UUID.fromString("0e4a7c2d-9b1f-4d36-8a5e-c3f7b9d1e207"), () -> Map.<State, List<TransitionModel<?, ?>>>of(
      Begin, List.of(
          onEvent(TagsReceived).to(States.Served)
              .assemble(c -> c.input())
              .trigger(TagsTold).with(tags -> tags).on(Request).identifiedBy(entityIdFromSession())
              .output(d -> d.t1())
      ),
      States.Served, List.of()
  ));

  /// Answers with the values of `X-Tag`, one per line, and two cookies
  static final HttpInboxRequest<Void> TagsRequest = HttpInboxRequest.matching(m -> m.requestLine().matches("PUT .*/tags"))
      .noContent()
      .notStored()
      .process(TagsReceived, Tags, r -> String.join("\n", r.message().headerValues("X-Tag")), newEntity())
      .response(TagsTold, c -> new HttpResponse<>(
          200,
          "OK",
          Headers.builder().add("Set-Cookie", "a=1").add("Set-Cookie", "b=2").build(),
          c.input().getBytes(StandardCharsets.UTF_8)
      ))
      .build("TagsRequest", UUID.fromString("0e4a7c2d-9b1f-4d36-8a5e-c3f7b9d1e208"));

  private static HttpInboxRequest.Builder<byte[]> matching(String requestLinePattern) {
    return HttpInboxRequest.matching(m -> m.requestLine().matches(requestLinePattern)).contentParser(m -> valid(m.body()));
  }

  static final HttpInboxRequest<byte[]> ArticleRequest = matching("GET .*/articles/.*")
      .notStored()
      .process(ArticleRequested, Article, newEntity())
      .build("ArticleRequest", UUID.fromString("0e4a7c2d-9b1f-4d36-8a5e-c3f7b9d1e203"));

  @Test
  public void answersRequestsNotStoredAndStartsAndStopsWithoutADataSource() throws Exception {
    var inbox = HttpInbox.of(List.of(ArticleRequest));
    try (var stateMachine = StateMachine.builder(inbox.entityTypes()).build()) {
      Listening listener = new NettyHttpServer(stateMachine, inbox).listen(0);
      try {
        HttpResponse<byte[]> response = new NettyHttpClient(new NettyHttpClientBuilder().build())
            .exchange(new HttpRequest<>(GET, URI.create("http://localhost:" + listener.port() + "/articles/hello"), Headers.of(), null), Duration.ofSeconds(5))
            .block(Duration.ofSeconds(5));
        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(new String(response.body(), StandardCharsets.UTF_8)).contains("Hello from the article");
      } finally {
        listener.close();
      }
    }
  }

  /// A header received several times is kept as several, in order, rather than joined, and every value of a header of
  /// the response is sent, e.g. two cookies set, which can't be joined in one header
  @Test
  public void whenHeaderRepeatedOverHttpThenValuesKeptApart() throws Exception {
    var inbox = HttpInbox.of(List.of(TagsRequest));
    try (var stateMachine = StateMachine.builder(inbox.entityTypes()).build()) {
      Listening listener = new NettyHttpServer(stateMachine, inbox).listen(0);
      try {
        HttpResponse<byte[]> response = new NettyHttpClient(new NettyHttpClientBuilder().build())
            .exchange(new HttpRequest<>(
                PUT,
                URI.create("http://localhost:" + listener.port() + "/tags"),
                Headers.builder().add("X-Tag", "a, b").add("X-Other", "c").add("x-tag", "d").build(),
                null
            ), Duration.ofSeconds(5))
            .block(Duration.ofSeconds(5));
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(new String(response.body(), StandardCharsets.UTF_8)).isEqualTo("a, b\nd");
        assertThat(response.headerValues("Set-Cookie")).containsExactly("a=1", "b=2");
      } finally {
        listener.close();
      }
    }
  }

  /// The message ids, which a deduplicated request claims, are stored, as is the request itself
  @Test
  public void refusesARequestWhichIsStored() {
    var stored = matching("PUT .*/stored/.*")
        .deduplicateOn(parseMessageId("PUT .*/stored/(.*)", 1))
        .process(ArticleRequested, Article, newEntity())
        .build("StoredRequest", UUID.fromString("0e4a7c2d-9b1f-4d36-8a5e-c3f7b9d1e204"));
    var inbox = HttpInbox.of(List.of(ArticleRequest, stored));
    assertThatThrownBy(() -> StateMachine.builder(inbox.entityTypes()).build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Entity type StoredRequest could store, but the state machine has no database")
        .hasMessageContaining("Entity type MessageIds could store")
        .hasMessageNotContaining("Entity type ArticleRequest");
  }

}
