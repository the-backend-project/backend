package com.github.thxmasj.backend.core.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.thxmasj.backend.core.Action;
import com.github.thxmasj.backend.core.Action.NoOutcome;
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
  /// run, its side effect may have happened.
  @Test
  public void actionWhoseTimeoutPassesWhileItRunsGivesTheOutcomeOfFailed() {
    var action = action(Duration.ofMillis(100), _ -> Mono.never(), _ -> new InputEvent<>(Unanswered, null));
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

  @Test
  public void noOutcomeIfFailedThrows() {
    var action = action(Duration.ofMinutes(1), _ -> Mono.empty(), _ -> {throw new IllegalStateException("Broken");});
    assertNull(outcome(action));
    assertEquals(1, runs.get());
  }

  @Test
  public void noOutcomeIfFailedReturnsNull() {
    var action = action(Duration.ofMinutes(1), _ -> Mono.empty(), _ -> null);
    assertNull(outcome(action));
    assertEquals(1, runs.get());
  }

}
