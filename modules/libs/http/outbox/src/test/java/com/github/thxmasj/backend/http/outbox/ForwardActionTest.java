package com.github.thxmasj.backend.http.outbox;

import static com.github.thxmasj.backend.http.outbox.EventTypes.ConnectionDropped;
import static com.github.thxmasj.backend.http.outbox.EventTypes.AccessTokenUnavailable;
import static com.github.thxmasj.backend.http.outbox.EventTypes.ConnectionFailed;
import static com.github.thxmasj.backend.http.outbox.EventTypes.NotSentInTime;
import static com.github.thxmasj.backend.http.outbox.EventTypes.NotStarted;
import static com.github.thxmasj.backend.http.outbox.EventTypes.ExchangeFailed;
import static com.github.thxmasj.backend.http.outbox.EventTypes.TimeoutExpired;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.thxmasj.backend.core.Action;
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
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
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
    var outcome = outcome((_, _) -> Mono.error(new HttpClient.TimeoutException(Duration.ofSeconds(3), null)));
    assertEquals(TimeoutExpired, outcome.eventType());
  }

  @Test
  public void connectFailureGivesConnectionFailed() {
    var outcome = outcome((_, _) -> Mono.error(new ConnectException("Connection refused")));
    assertEquals(ConnectionFailed, outcome.eventType());
  }

  /// A request for which no access token could be had isn't sent
  @Test
  public void missingAccessTokenGivesAccessTokenUnavailable() {
    var failure = new HttpClient.AccessTokenUnavailableException(new IllegalStateException("No token"));
    var outcome = outcome((_, _) -> Mono.error(failure));
    assertEquals(AccessTokenUnavailable, outcome.eventType());
  }

  /// The request may have been sent and handled, unlike one whose connection failed
  @Test
  public void droppedConnectionGivesConnectionDropped() {
    var failure = new HttpClient.ConnectionDroppedException(new IOException("Connection reset"));
    assertEquals(ConnectionDropped, outcome((_, _) -> Mono.error(failure)).eventType());
  }

  /// An exception the client throws rather than giving a Mono may come after it sent the request, so the request may
  /// have been handled
  @Test
  public void exceptionThrownByTheClientGivesExchangeFailed() {
    var outcome = outcome((_, _) -> {throw new IllegalArgumentException("Unsupported header");});
    assertEquals(ExchangeFailed, outcome.eventType());
  }

  /// Not a timeout, so not told as one
  @Test
  public void otherFailureOfTheExchangeGivesExchangeFailed() {
    assertEquals(ExchangeFailed, outcome((_, _) -> Mono.error(new IllegalStateException("Unexpected"))).eventType());
  }

  /// The client may wait for an access token for the time left of the inflight timeout, so that a request without one
  /// is told as such before the timeout passes
  @Test
  public void clientMayWaitForTheTimeLeftOfTheInflightTimeout() {
    var maxWait = new AtomicReference<Duration>();
    var clock = Clock.systemUTC();
    outcome((_, wait) -> {maxWait.set(wait); return Mono.error(new ConnectException("Connection refused"));},
        ZonedDateTime.now(clock).minus(inflightTimeout).plusSeconds(30), clock);
    assertTrue(maxWait.get().compareTo(Duration.ofSeconds(30)) <= 0, "Max wait: " + maxWait.get());
    assertTrue(maxWait.get().compareTo(Duration.ofSeconds(20)) > 0, "Max wait: " + maxWait.get());
  }

  /// The action's own timeout, as the client doesn't time out before the inflight timeout
  @Test
  public void timeoutOfTheActionGivesTimeoutExpired() {
    var clock = Clock.systemUTC();
    var triggeredAt = ZonedDateTime.now(clock).minus(inflightTimeout).plus(Duration.ofMillis(200));
    var outcome = outcome((_, _) -> Mono.never(), triggeredAt, clock);
    assertEquals(TimeoutExpired, outcome.eventType());
  }

  /// A request whose inflight timeout had passed before it could be sent, e.g. as the transaction dispatching it took
  /// that long, isn't sent: certainly not handled
  @Test
  public void requestNotSentAsTheInflightTimeoutHadPassedGivesNotSentInTime() {
    var sent = new AtomicBoolean();
    var clock = Clock.systemUTC();
    var triggeredAt = ZonedDateTime.now(clock).minus(inflightTimeout);
    var outcome = outcome((_, _) -> {sent.set(true); return Mono.empty();}, triggeredAt, clock);
    assertEquals(NotSentInTime, outcome.eventType());
    assertFalse(sent.get());
  }

  /// A request whose action couldn't be started, e.g. as the scheduler refused it under load, isn't sent: certainly not
  /// handled, and told apart from one whose inflight timeout had passed
  @Test
  public void requestWhoseActionCouldNotBeStartedGivesNotStarted() {
    var action = new ForwardAction((_, _) -> Mono.empty(), inflightTimeout);
    var outcome = action.failed(new Action.NotStarted(action, new RejectedExecutionException("Full")));
    assertEquals(NotStarted, outcome.eventType());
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
