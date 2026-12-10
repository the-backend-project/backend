package com.github.thxmasj.backend.http.outbox;

import static com.github.thxmasj.backend.http.outbox.EventTypes.ConnectionDropped;
import static com.github.thxmasj.backend.http.outbox.EventTypes.AccessTokenUnavailable;
import static com.github.thxmasj.backend.http.outbox.EventTypes.ConnectionFailed;
import static com.github.thxmasj.backend.http.outbox.EventTypes.NotSentInTime;
import static com.github.thxmasj.backend.http.outbox.EventTypes.ExchangeFailed;
import static com.github.thxmasj.backend.http.outbox.EventTypes.TimeoutExpired;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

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
import java.util.concurrent.atomic.AtomicBoolean;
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

  /// A request for which no access token could be had isn't sent
  @Test
  public void missingAccessTokenGivesAccessTokenUnavailable() {
    var outcome = outcome(_ -> Mono.error(new HttpClient.AccessTokenUnavailableException(new IllegalStateException("No token"))));
    assertEquals(AccessTokenUnavailable, outcome.eventType());
  }

  /// The request may have been sent and handled, unlike one whose connection failed
  @Test
  public void droppedConnectionGivesConnectionDropped() {
    assertEquals(ConnectionDropped, outcome(_ -> Mono.error(new HttpClient.ConnectionDroppedException(new IOException("Connection reset")))).eventType());
  }

  /// An exception the client throws rather than giving a Mono may come after it sent the request, so the request may
  /// have been handled
  @Test
  public void exceptionThrownByTheClientGivesExchangeFailed() {
    assertEquals(ExchangeFailed, outcome(_ -> {throw new IllegalArgumentException("Unsupported header");}).eventType());
  }

  /// Not a timeout, so not told as one
  @Test
  public void otherFailureOfTheExchangeGivesExchangeFailed() {
    assertEquals(ExchangeFailed, outcome(_ -> Mono.error(new IllegalStateException("Unexpected"))).eventType());
  }

  /// The action's own timeout, as the client doesn't time out before the inflight timeout
  @Test
  public void timeoutOfTheActionGivesTimeoutExpired() {
    var clock = Clock.systemUTC();
    var outcome = outcome(_ -> Mono.never(), ZonedDateTime.now(clock).minus(inflightTimeout).plus(Duration.ofMillis(200)), clock);
    assertEquals(TimeoutExpired, outcome.eventType());
  }

  /// A request whose inflight timeout had passed before it could be sent, e.g. as the transaction dispatching it took
  /// that long, isn't sent: certainly not handled
  @Test
  public void requestNotSentAsTheInflightTimeoutHadPassedGivesNotSentInTime() {
    var sent = new AtomicBoolean();
    var clock = Clock.systemUTC();
    var outcome = outcome(_ -> {sent.set(true); return Mono.empty();}, ZonedDateTime.now(clock).minus(inflightTimeout), clock);
    assertEquals(NotSentInTime, outcome.eventType());
    assertFalse(sent.get());
  }

  private static final Duration inflightTimeout = Duration.ofMinutes(1);

  /// The outcome of the forward action with the client, as core runs it
  private static InputEvent<?> outcome(HttpClient client) {
    var clock = Clock.systemUTC();
    return outcome(client, ZonedDateTime.now(clock), clock);
  }

  private static InputEvent<?> outcome(HttpClient client, ZonedDateTime dispatchedAt, Clock clock) {
    var action = new ForwardAction(client, inflightTimeout);
    var request = new HttpRequest<byte[]>(Method.GET, URI.create("http://localhost/"));
    return new ActionTrigger<>(action, request, EventLog.empty(UUID.randomUUID(), null), dispatchedAt)
        .trigger(clock)
        .block(Duration.ofSeconds(10));
  }

}
