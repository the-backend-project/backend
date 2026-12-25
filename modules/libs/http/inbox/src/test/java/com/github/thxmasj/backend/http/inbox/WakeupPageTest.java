package com.github.thxmasj.backend.http.inbox;

import static com.github.thxmasj.backend.http.HttpRequest.Method.GET;
import static com.github.thxmasj.backend.http.inbox.HttpInboxWithoutDatabaseTest.ArticleRequest;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.thxmasj.backend.core.StateMachine;
import com.github.thxmasj.backend.core.database.DataSourceBuilder;
import com.github.thxmasj.backend.core.database.Database;
import com.github.thxmasj.backend.core.database.DatabaseClient.Config;
import com.github.thxmasj.backend.core.database.DatabaseClient.Config.Authentication;
import com.github.thxmasj.backend.core.database.DatabaseWakeup;
import com.github.thxmasj.backend.http.Headers;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpResponse;
import com.github.thxmasj.backend.http.inbox.HttpServer.Listening;
import com.github.thxmasj.backend.http.outbox.NettyHttpClient;
import com.github.thxmasj.backend.http.outbox.NettyHttpClientBuilder;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

/// The page an inbox answers a browser with while the database wakes up, with a database which doesn't answer, as
/// nothing listens on its port, the way a paused database doesn't while it resumes
public class WakeupPageTest {

  private static final Duration timeout = Duration.ofSeconds(5);

  @Test
  public void answersABrowserWithThePageWhileTheDatabaseDoesNotAnswer() throws Exception {
    Database database = Database.named("pgsql-jdbc");
    Config config = new Config("localhost", unusedPort(), "work", "user", "password", true, 2, timeout, Authentication.SqlPassword);
    DatabaseWakeup wakeup = new DataSourceBuilder(database, config).buildWaking(Duration.ofSeconds(60), Clock.systemUTC());
    var inbox = HttpInbox.of(List.of(ArticleRequest))
        .wakeupPage(wakeup, Duration.ofSeconds(5), remaining -> "<p>Starting up, about " + remaining.toSeconds() + " seconds left</p>");
    // Built without connecting, as the database is named, and with the schema created elsewhere
    try (wakeup;
         var stateMachine = StateMachine.builder(inbox.entityTypes(), database, database.client(wakeup.dataSource()), "wakeup").build()) {
      assertThat(wakeup.isAwake()).isFalse();
      Listening listener = new NettyHttpServer(stateMachine, inbox).listen(0);
      try {
        HttpResponse<byte[]> page = get(listener, "/orders?id=42", "text/html,application/xhtml+xml,*/*;q=0.8");
        assertThat(page.statusCode()).isEqualTo(503);
        assertThat(page.headers().firstValue("Content-Type")).hasValue("text/html;charset=UTF-8");
        assertThat(page.headers().firstValue("Retry-After")).hasValue("5");
        assertThat(page.headers().firstValue("Cache-Control")).hasValue("no-store");
        assertThat(new String(page.body(), StandardCharsets.UTF_8)).matches("<p>Starting up, about [0-9]+ seconds left</p>");
        int secondsLeft = Integer.parseInt(new String(page.body(), StandardCharsets.UTF_8).replaceAll("\\D", ""));
        assertThat(secondsLeft).isBetween(1, 60);

        // Requests of other clients, and other methods, are routed to the requests of the inbox, here one not stored
        assertThat(get(listener, "/articles/hello", "application/json").statusCode()).isEqualTo(201);
        assertThat(get(listener, "/articles/hello", null).statusCode()).isEqualTo(201);
      } finally {
        listener.close();
      }
    }
  }

  @Test
  public void goesFirstAndIsServedOnce() throws Exception {
    Database database = Database.named("pgsql-jdbc");
    Config config = new Config("localhost", unusedPort(), "work", "user", "password", true, 2, timeout, Authentication.SqlPassword);
    try (DatabaseWakeup wakeup = new DataSourceBuilder(database, config).buildWaking(Duration.ofSeconds(60), Clock.systemUTC())) {
      try {
        var inbox = HttpInbox.of(List.of(ArticleRequest)).wakeupPage(wakeup, Duration.ofSeconds(5), _ -> "");
        assertThat(inbox.requests()).extracting(HttpInboxRequest::name).containsExactly("WakeupPageRequest", "ArticleRequest");
        // Not a request of the API, so neither in the OpenAPI description nor a tool of an MCP server
        assertThat(inbox.requests().getFirst().description()).isEmpty();
        assertThatThrownBy(() -> inbox.wakeupPage(wakeup, Duration.ofSeconds(5), _ -> ""))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("The inbox already serves a wake-up page");
        assertThatThrownBy(() -> HttpInbox.of(List.of(ArticleRequest)).wakeupPage(wakeup, Duration.ofMillis(500), _ -> ""))
            .isInstanceOf(IllegalArgumentException.class);
      } finally {
        ((AutoCloseable) wakeup.dataSource()).close();
      }
    }
  }

  private static int unusedPort() throws IOException {
    try (var socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    }
  }

  private static HttpResponse<byte[]> get(Listening listener, String path, String accept) {
    Headers headers = accept != null ? Headers.of("Accept", accept) : Headers.of();
    return new NettyHttpClient(new NettyHttpClientBuilder().build())
        .exchange(new HttpRequest<>(GET, URI.create("http://localhost:" + listener.port() + path), headers, null), timeout)
        .block(timeout);
  }

}
