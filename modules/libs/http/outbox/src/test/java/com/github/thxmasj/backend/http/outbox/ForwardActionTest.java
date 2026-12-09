package com.github.thxmasj.backend.http.outbox;

import static com.github.thxmasj.backend.http.outbox.EventTypes.ConnectionDropped;
import static com.github.thxmasj.backend.http.outbox.EventTypes.ConnectionFailed;
import static com.github.thxmasj.backend.http.outbox.EventTypes.TimeoutExpired;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.github.thxmasj.backend.core.EventLog;
import com.github.thxmasj.backend.core.InputEvent;
import com.github.thxmasj.backend.core.internal.ActionTrigger;
import com.github.thxmasj.backend.http.HttpClient;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpRequest.Method;
import com.github.thxmasj.backend.http.NettyHttpClient;
import com.github.thxmasj.backend.http.NettyHttpClientBuilder;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

public class ForwardActionTest {

  /// An outbox request moves on by its inflight timeout at the latest, whatever the timeouts of its HTTP client
  @Test
  public void timeoutIsTheInflightTimeoutOfTheOutbox() {
    var client = new NettyHttpClient(new NettyHttpClientBuilder().responseTimeout(Duration.ofSeconds(3)).build());
    assertEquals(Duration.ofSeconds(7), new ForwardAction(client, Duration.ofSeconds(7)).timeout());
  }

  /// A timeout of the HTTP client gives the outcome `TimeoutExpired` at once, not at the inflight timeout
  @Test
  public void clientTimeoutGivesTimeoutExpired() {
    assertEquals(TimeoutExpired, outcome(_ -> Mono.error(new HttpClient.TimeoutException(Duration.ofSeconds(3), null))).eventType());
  }

  @Test
  public void connectFailureGivesConnectionFailed() {
    assertEquals(ConnectionFailed, outcome(_ -> Mono.error(new ConnectException("Connection refused"))).eventType());
  }

  /// The request may have been sent and handled, unlike one whose connection failed
  @Test
  public void droppedConnectionGivesConnectionDropped() {
    assertEquals(ConnectionDropped, outcome(_ -> Mono.error(new HttpClient.ConnectionDroppedException(new IOException("Connection reset")))).eventType());
  }

  /// The outcome of the forward action with the client, as core runs it
  private static InputEvent<?> outcome(HttpClient client) {
    var action = new ForwardAction(client, Duration.ofMinutes(1));
    var request = new HttpRequest<byte[]>(Method.GET, URI.create("http://localhost/"));
    var clock = Clock.systemUTC();
    return new ActionTrigger<>(action, request, EventLog.empty(UUID.randomUUID(), null), ZonedDateTime.now(clock))
        .trigger(clock)
        .block(Duration.ofSeconds(10));
  }

}
