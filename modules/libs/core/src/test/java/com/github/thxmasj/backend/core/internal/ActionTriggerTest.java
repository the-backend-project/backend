package com.github.thxmasj.backend.core.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.thxmasj.backend.core.Action;
import com.github.thxmasj.backend.core.Action.NoOutcome;
import com.github.thxmasj.backend.core.Action.NoOutcomeStored;
import com.github.thxmasj.backend.core.Action.NotRun;
import com.github.thxmasj.backend.core.EventLog;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.InputEvent;
import java.time.Clock;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

public class ActionTriggerTest {

  static final EventType<Void, Void> Answered = EventType.of("Answered", UUID.randomUUID());
  static final EventType<Void, Void> Unanswered = EventType.of("Unanswered", UUID.randomUUID());

  private final Clock clock = Clock.systemUTC();
  private final AtomicInteger runs = new AtomicInteger();
  private Throwable failure;

  /// An action with the timeout, which runs the function, counts its runs, and records the failure it is given
  private Action<Void> action(Duration timeout, Function<Void, Mono<InputEvent<?>>> execute, Function<Throwable, InputEvent<?>> failed) {
    return new Action<>() {
      @Override public String name() {return "Asking";}
      @Override public Duration timeout() {return timeout;}
      @Override public Mono<InputEvent<?>> execute(Void data) {
        runs.incrementAndGet();
        return execute.apply(data);
      }
      @Override public InputEvent<?> failed(Throwable f) {
        failure = f;
        return failed.apply(f);
      }
    };
  }

  private Action<Void> action(Function<Void, Mono<InputEvent<?>>> execute) {
    return action(Duration.ofMinutes(1), execute, _ -> new InputEvent<>(Unanswered, null));
  }

  private InputEvent<?> outcome(Action<Void> action, ZonedDateTime triggeredAt) {
    return new ActionTrigger<>(action, null, EventLog.empty(UUID.randomUUID(), null), triggeredAt)
        .trigger(clock)
        .block(Duration.ofSeconds(10));
  }

  private InputEvent<?> outcome(Action<Void> action) {
    return outcome(action, ZonedDateTime.now(clock));
  }

  @Test
  public void outcomeOfTheActionIsItsOwn() {
    assertEquals(Answered, outcome(action(_ -> Mono.just(new InputEvent<>(Answered, null)))).eventType());
    assertNull(failure);
    assertEquals(1, runs.get());
  }

  @Test
  public void actionWhichFailsGivesTheOutcomeOfFailed() {
    var cause = new IllegalStateException("No line");
    assertEquals(Unanswered, outcome(action(_ -> Mono.error(cause))).eventType());
    assertEquals(cause, failure);
    assertEquals(1, runs.get());
  }

  @Test
  public void actionWhichCompletesEmptyGivesTheOutcomeOfFailed() {
    assertEquals(Unanswered, outcome(action(_ -> Mono.empty())).eventType());
    assertInstanceOf(NoOutcome.class, failure);
    assertEquals(1, runs.get());
  }

  /// The timeout is counted from the event which triggered the action, here one whose timeout has passed already, so
  /// the action isn't run, which would only start its side effect to cancel it
  @Test
  public void actionWhoseTimeoutHasPassedIsNotRunAndGivesTheOutcomeOfFailed() {
    var action = action(_ -> Mono.just(new InputEvent<>(Answered, null)));
    assertEquals(Unanswered, outcome(action, ZonedDateTime.now(clock).minus(action.timeout())).eventType());
    assertInstanceOf(NotRun.class, failure);
    assertEquals(0, runs.get());
  }

  /// An action which runs, but doesn't give its outcome before its timeout passes, is cancelled. Unlike one which isn't
  /// run, its side effect may have happened. The timeout is long enough for the action to be run on a busy machine,
  /// before it passes.
  @Test
  public void actionWhoseTimeoutPassesWhileItRunsGivesTheOutcomeOfFailed() {
    var action = action(Duration.ofSeconds(1), _ -> Mono.never(), _ -> new InputEvent<>(Unanswered, null));
    assertEquals(Unanswered, outcome(action).eventType());
    assertInstanceOf(TimeoutException.class, failure);
    assertFalse(failure instanceof NotRun);
    assertEquals(1, runs.get());
  }

  @Test
  public void actionWithoutTheEventWhichTriggeredItFails() {
    var trigger = new ActionTrigger<>(action(_ -> Mono.just(new InputEvent<>(Answered, null))), null, EventLog.empty(UUID.randomUUID(), null));
    var e = assertThrows(IllegalStateException.class, () -> trigger.trigger(clock).block(Duration.ofSeconds(10)));
    assertTrue(e.getMessage().contains("without the event which triggered it"), e.getMessage());
    assertEquals(0, runs.get());
  }

  /// The exception failed throws is the cause, and isn't changed, as it may be the application's, e.g. a constant
  @Test
  public void noOutcomeStoredIfFailedThrows() {
    var thrown = new IllegalStateException("Broken");
    var action = action(Duration.ofMinutes(1), _ -> Mono.empty(), _ -> {throw thrown;});
    var e = assertThrows(NoOutcomeStored.class, () -> outcome(action));
    assertSame(thrown, e.getCause());
    assertEquals(0, thrown.getSuppressed().length);
    assertTrue(e.getMessage().contains(NoOutcome.class.getName()), e.getMessage());
    assertEquals(1, runs.get());
  }

  @Test
  public void noOutcomeStoredIfFailedReturnsNull() {
    var action = action(Duration.ofMinutes(1), _ -> Mono.empty(), _ -> null);
    var e = assertThrows(NoOutcomeStored.class, () -> outcome(action));
    assertNull(e.getCause());
    assertTrue(e.getMessage().contains(NoOutcome.class.getName()), e.getMessage());
    assertEquals(1, runs.get());
  }

  /// The action's failure is told by its class only, as its message may have data, e.g. the URI of a request with its
  /// query
  @Test
  public void noOutcomeStoredHasNotTheMessageOfTheActionsFailure() {
    var action = action(Duration.ofMinutes(1), _ -> Mono.error(new IllegalArgumentException("https://host/?token=secret")), _ -> null);
    var e = assertThrows(NoOutcomeStored.class, () -> outcome(action));
    assertTrue(e.getMessage().contains(IllegalArgumentException.class.getName()), e.getMessage());
    assertFalse(e.getMessage().contains("secret"), e.getMessage());
    assertNull(e.getCause());
  }

  /// The timeout bounds an action which blocks before it gives its Mono, e.g. waiting for an access token, which would
  /// give its own outcome only long after the timeout
  @Test
  public void actionWhichBlocksBeforeGivingItsMonoIsBoundByItsTimeout() {
    var action = action(Duration.ofMillis(200), _ -> {
      try {
        Thread.sleep(Duration.ofSeconds(5));
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      }
      return Mono.just(new InputEvent<>(Answered, null));
    }, _ -> new InputEvent<>(Unanswered, null));
    assertEquals(Unanswered, new ActionTrigger<>(action, null, EventLog.empty(UUID.randomUUID(), null), ZonedDateTime.now(clock))
        .trigger(clock)
        .block(Duration.ofSeconds(2)).eventType());
    assertInstanceOf(TimeoutException.class, failure);
  }

}
