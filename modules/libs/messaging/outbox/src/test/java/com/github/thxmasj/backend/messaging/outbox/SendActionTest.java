package com.github.thxmasj.backend.messaging.outbox;

import static com.github.thxmasj.backend.messaging.outbox.EventTypes.NotSentInTime;
import static com.github.thxmasj.backend.messaging.outbox.EventTypes.SendFailed;
import static com.github.thxmasj.backend.messaging.outbox.EventTypes.SendNotScheduled;
import static com.github.thxmasj.backend.messaging.outbox.EventTypes.TimeoutExpired;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.thxmasj.backend.core.Action;
import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EventLog;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.InputEvent;
import com.github.thxmasj.backend.core.internal.ActionTrigger;
import java.time.Clock;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

public class SendActionTest {

  /// A failure of the transport before which the message certainly wasn't sent
  private static final EventType<Void, Void> Refused = EventType.of("Refused", UUID.randomUUID());
  /// A failure of the transport after which the message may have been sent
  private static final EventType<Void, Void> Lost = EventType.of("Lost", UUID.randomUUID());

  private static final class RefusedException extends RuntimeException {}
  private static final class LostException extends RuntimeException {}
  private static final class OwnTimeoutException extends RuntimeException {}

  /// A transport sending with the given function, which tells its own failures apart
  private static Transport<String, String> transport(BiFunction<String, Duration, Mono<String>> send) {
    return new Transport<>() {
      @Override
      public Mono<String> send(String message, Duration maxWait) {
        return send.apply(message, maxWait);
      }

      @Override
      public String checked(String message) {
        if (message.isEmpty())
          throw new IllegalArgumentException("Empty");
        return message;
      }

      @Override
      public List<EventType<Void, Void>> notSent() {
        return List.of(Refused);
      }

      @Override
      public List<EventType<Void, Void>> maybeSent() {
        return List.of(Lost);
      }

      @Override
      public EventType<Void, Void> failure(Throwable failure) {
        return switch (failure) {
          case RefusedException _ -> Refused;
          case LostException _ -> Lost;
          case OwnTimeoutException _ -> TimeoutExpired;
          default -> null;
        };
      }
    };
  }

  /// An outbox request moves on by its inflight timeout at the latest, whatever the timeouts of its transport
  @Test
  public void timeoutIsTheInflightTimeoutOfTheOutbox() {
    assertEquals(Duration.ofSeconds(7), new SendAction<>(transport((_, _) -> Mono.empty()), DataType.string(), Duration.ofSeconds(7)).timeout());
  }

  /// The failures of the outbox's own come with those of the transport
  @Test
  public void failuresAreTheOutboxsAndTheTransports() {
    var action = new SendAction<>(transport((_, _) -> Mono.empty()), DataType.string(), inflightTimeout);
    assertEquals(List.of(NotSentInTime, SendNotScheduled, Refused), action.notSent());
    assertEquals(List.of(TimeoutExpired, SendFailed, Lost), action.maybeSent());
  }

  @Test
  public void replyGivesReplyReceived() {
    var outcome = outcome((message, _) -> Mono.just("Reply to " + message));
    assertEquals("Reply received", outcome.eventType().name());
    assertEquals("Reply to Hello", outcome.data());
  }

  /// A timeout of the transport gives the outcome `TimeoutExpired` at once, not at the inflight timeout
  @Test
  public void transportTimeoutGivesTimeoutExpired() {
    assertEquals(TimeoutExpired, outcome((_, _) -> Mono.error(new OwnTimeoutException())).eventType());
  }

  @Test
  public void failuresOfTheTransportGiveItsEventTypes() {
    assertEquals(Refused, outcome((_, _) -> Mono.error(new RefusedException())).eventType());
    assertEquals(Lost, outcome((_, _) -> Mono.error(new LostException())).eventType());
  }

  /// An exception the transport throws rather than giving a Mono may come after it sent the message, so the message
  /// may have been handled
  @Test
  public void exceptionThrownByTheTransportGivesSendFailed() {
    var outcome = outcome((_, _) -> {throw new IllegalArgumentException("Unsupported header");});
    assertEquals(SendFailed, outcome.eventType());
  }

  /// Not a failure the transport tells apart, nor a timeout, so not told as one
  @Test
  public void otherFailureOfTheSendGivesSendFailed() {
    assertEquals(SendFailed, outcome((_, _) -> Mono.error(new IllegalStateException("Unexpected"))).eventType());
  }

  /// The transport checks the message in the transition dispatching it
  @Test
  public void messageIsCheckedByTheTransport() {
    var action = new SendAction<>(transport((_, _) -> Mono.empty()), DataType.string(), inflightTimeout);
    assertEquals("Hello", action.message("Hello"));
    assertThrows(IllegalArgumentException.class, () -> action.message(""));
  }

  /// The transport may wait for what the message needs, e.g. an access token, for the time left of the inflight
  /// timeout, so that a message without it is told as such before the timeout passes
  @Test
  public void transportMayWaitForTheTimeLeftOfTheInflightTimeout() {
    var maxWait = new AtomicReference<Duration>();
    var clock = Clock.systemUTC();
    outcome((_, wait) -> {maxWait.set(wait); return Mono.error(new RefusedException());},
        ZonedDateTime.now(clock).minus(inflightTimeout).plusSeconds(30), clock);
    assertTrue(maxWait.get().compareTo(Duration.ofSeconds(30)) <= 0, "Max wait: " + maxWait.get());
    assertTrue(maxWait.get().compareTo(Duration.ofSeconds(20)) > 0, "Max wait: " + maxWait.get());
  }

  /// The action's own timeout, as the transport doesn't time out before the inflight timeout
  @Test
  public void timeoutOfTheActionGivesTimeoutExpired() {
    var clock = Clock.systemUTC();
    var triggeredAt = ZonedDateTime.now(clock).minus(inflightTimeout).plus(Duration.ofMillis(200));
    var outcome = outcome((_, _) -> Mono.never(), triggeredAt, clock);
    assertEquals(TimeoutExpired, outcome.eventType());
  }

  /// A message whose inflight timeout had passed before it could be sent, e.g. as the transaction dispatching it took
  /// that long, isn't sent: certainly not handled
  @Test
  public void messageNotSentAsTheInflightTimeoutHadPassedGivesNotSentInTime() {
    var sent = new AtomicBoolean();
    var clock = Clock.systemUTC();
    var triggeredAt = ZonedDateTime.now(clock).minus(inflightTimeout);
    var outcome = outcome((_, _) -> {sent.set(true); return Mono.empty();}, triggeredAt, clock);
    assertEquals(NotSentInTime, outcome.eventType());
    assertFalse(sent.get());
  }

  /// A message whose action couldn't be started, e.g. as the scheduler refused it under load, isn't sent: certainly
  /// not handled, and told apart from one whose inflight timeout had passed
  @Test
  public void messageWhoseActionCouldNotBeStartedGivesSendNotScheduled() {
    var action = new SendAction<>(transport((_, _) -> Mono.empty()), DataType.string(), inflightTimeout);
    var outcome = action.failed(new Action.NotStarted(action, new RejectedExecutionException("Full")));
    assertEquals(SendNotScheduled, outcome.eventType());
  }

  private static final Duration inflightTimeout = Duration.ofMinutes(1);

  /// The outcome of the send action with the transport, as core runs it
  private static InputEvent<?> outcome(BiFunction<String, Duration, Mono<String>> send) {
    var clock = Clock.systemUTC();
    return outcome(send, ZonedDateTime.now(clock), clock);
  }

  private static InputEvent<?> outcome(
      BiFunction<String, Duration, Mono<String>> send,
      ZonedDateTime dispatchedAt,
      Clock clock
  ) {
    var action = new SendAction<>(transport(send), DataType.string(), inflightTimeout);
    return new ActionTrigger<>(action, "Hello", EventLog.empty(UUID.randomUUID(), null), dispatchedAt)
        .trigger(clock)
        .block(Duration.ofSeconds(10));
  }

}
