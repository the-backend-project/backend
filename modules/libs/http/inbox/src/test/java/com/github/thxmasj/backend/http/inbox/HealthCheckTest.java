package com.github.thxmasj.backend.http.inbox;

import static com.github.thxmasj.backend.http.HttpRequest.Method.GET;
import static com.github.thxmasj.backend.http.inbox.HttpInboxWithoutDatabaseTest.Article;
import static com.github.thxmasj.backend.http.inbox.HttpInboxWithoutDatabaseTest.ArticleRequest;
import static com.github.thxmasj.backend.http.inbox.HttpInboxWithoutDatabaseTest.ArticleRequested;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequest.newEntity;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.thxmasj.backend.core.StateMachine;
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
import java.util.UUID;
import org.junit.jupiter.api.Test;

/// The health check of an inbox, answered by a state machine without a database, as it stores nothing
public class HealthCheckTest {

  @Test
  public void answersTheHealthCheckWithoutADatabase() throws Exception {
    var inbox = HttpInbox.of(List.of(ArticleRequest)).healthCheck("/health");
    try (var stateMachine = StateMachine.builder(inbox.entityTypes()).build()) {
      Listening listener = new NettyHttpServer(stateMachine, inbox).listen(0);
      try {
        HttpResponse<byte[]> health = get(listener, "/health");
        assertThat(health.statusCode()).isEqualTo(200);
        assertThat(health.headerValue("Content-Type")).isEqualTo("text/plain;charset=UTF-8");
        assertThat(health.headerValue("Cache-Control")).isEqualTo("no-store");
        assertThat(new String(health.body(), StandardCharsets.UTF_8)).isEqualTo("OK");
        // Other requests are routed to the requests of the inbox
        assertThat(get(listener, "/articles/hello").statusCode()).isEqualTo(201);
      } finally {
        listener.close();
      }
    }
  }

  @Test
  public void goesFirstAndIsAnsweredOnce() {
    var inbox = HttpInbox.of(List.of(ArticleRequest)).healthCheck("/health");
    assertThat(inbox.requests()).extracting(HttpInboxRequest::name).containsExactly("HealthCheckRequest", "ArticleRequest");
    // Not a request of the API, so neither in the OpenAPI description nor a tool of an MCP server
    assertThat(inbox.requests().getFirst().description()).isEmpty();
    assertThatThrownBy(() -> inbox.healthCheck("/healthz"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("The inbox already answers health checks");
  }

  @Test
  public void refusesAPathTakingTheRequestsOfAnInboxRequest() {
    var status = HttpInboxRequest.matching(GET, "/health")
        .noContent()
        .notStored()
        .process(ArticleRequested, Article, newEntity())
        .build("StatusRequest", UUID.fromString("0e4a7c2d-9b1f-4d36-8a5e-c3f7b9d1e209"));
    assertThatThrownBy(() -> HttpInbox.of(List.of(status)).healthCheck("/health"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("The health check at /health takes the requests of StatusRequest (GET /health)");
    assertThatThrownBy(() -> HttpInbox.of(List.of(ArticleRequest)).healthCheck("health"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private static HttpResponse<byte[]> get(Listening listener, String path) {
    return new NettyHttpClient(new NettyHttpClientBuilder().build())
        .exchange(new HttpRequest<>(GET, URI.create("http://localhost:" + listener.port() + path), Headers.of(), null), Duration.ofSeconds(5))
        .block(Duration.ofSeconds(5));
  }

}
