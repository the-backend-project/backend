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
import com.github.thxmasj.backend.core.Action.NotStarted;
import com.github.thxmasj.backend.core.Action.UndeclaredOutcome;
import com.github.thxmasj.backend.core.EventLog;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.InputEvent;
import java.util.List;
import java.time.Clock;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

public class ActionTriggerTest {

  static final EventType<Void, Void> Answered = EventType.of("Answered", UUID.randomUUID());
  static final EventType<Void, Void> Unanswered = EventType.of("Unanswered", UUID.randomUUID());
  static final EventType<Void, Void> Misplaced = EventType.of("Misplaced", UUID.randomUUID());

  private final Clock clock = Clock.systemUTC();
  private final AtomicInteger runs = new AtomicInteger();
  private Throwable failure;
  private Duration timeLeft;

  /// An action with the timeout, which runs the function, counts its runs, and records the failure it is given
  private Action<Void> action(Duration timeout, Function<Void, Mono<InputEvent<?>>> execute, Function<Throwable, InputEvent<?>> failed) {
    return new Action<>() {
      @Override public String name() {return "Asking";}
      @Override public List<EventType<?, ?>> outcomes() {return List.of(Answered, Unanswered);}
      @Override public Duration timeout() {return timeout;}
      @Override public Mono<InputEvent<?>> execute(Void data, Duration timeLeft) {
        runs.incrementAndGet();
        ActionTriggerTest.this.timeLeft = timeLeft;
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
    return outcome(action, triggeredAt, clock);
  }

  private InputEvent<?> outcome(Action<Void> action, ZonedDateTime triggeredAt, Clock clock) {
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

  /// An action whose timeout passes while it waits for a thread to run on, as all are busy, isn't run either, so its
  /// side effect certainly didn't happen
  @Test
  public void actionWhoseTimeoutPassesBeforeItGetsAThreadIsNotRun() throws InterruptedException {
    int threads = Schedulers.DEFAULT_BOUNDED_ELASTIC_SIZE;
    var busy = new CountDownLatch(threads);
    var release = new CountDownLatch(1);
    var blockers = new ArrayList<Disposable>();
    try {
      for (int i = 0; i < threads; i++)
        blockers.add(Schedulers.boundedElastic().schedule(() -> {
          busy.countDown();
          try {
            release.await();
          } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
          }
        }));
      assertTrue(busy.await(10, TimeUnit.SECONDS));
      var action = action(Duration.ofMillis(300), _ -> Mono.just(new InputEvent<>(Answered, null)), _ -> new InputEvent<>(Unanswered, null));
      assertEquals(Unanswered, outcome(action).eventType());
      assertInstanceOf(NotRun.class, failure);
    } finally {
      release.countDown();
      blockers.forEach(Disposable::dispose);
    }
    // Not run later either, once a thread is free
    Thread.sleep(200);
    assertEquals(0, runs.get());
  }

  /// The action is given the time left until its timeout passes, so that what it waits for can give up in time
  @Test
  public void actionIsGivenTheTimeLeftUntilItsTimeout() {
    var action = action(_ -> Mono.just(new InputEvent<>(Answered, null)));
    assertEquals(Answered, outcome(action, ZonedDateTime.now(clock).minusSeconds(30)).eventType());
    assertTrue(timeLeft.compareTo(Duration.ofSeconds(30)) <= 0, "Time left: " + timeLeft);
    assertTrue(timeLeft.compareTo(Duration.ofSeconds(20)) > 0, "Time left: " + timeLeft);
  }

  /// The time left is counted by the timer which cancels the action, not by the clock of the state machine, which may
  /// be another than the system's, e.g. one moved in a test. The clock only tells how much of the timeout was left
  /// when the action was triggered.
  @Test
  public void timeLeftIsCountedByTheTimerWhichCancelsTheAction() {
    var offset = Clock.offset(clock, Duration.ofHours(1));
    var action = action(_ -> Mono.just(new InputEvent<>(Answered, null)));
    assertEquals(Answered, outcome(action, ZonedDateTime.now(offset).minusSeconds(30), offset).eventType());
    assertTrue(timeLeft.compareTo(Duration.ofSeconds(30)) <= 0, "Time left: " + timeLeft);
    assertTrue(timeLeft.compareTo(Duration.ofSeconds(20)) > 0, "Time left: " + timeLeft);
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

  /// The timeout is counted from the event which triggered the action, so the trigger can't be made without it
  @Test
  public void actionTriggerWithoutTheTimestampOfItsEventIsRefused() {
    var action = action(_ -> Mono.just(new InputEvent<>(Answered, null)));
    assertThrows(NullPointerException.class, () -> new ActionTrigger<>(action, null, EventLog.empty(UUID.randomUUID(), null), null));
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

  /// An outcome of a type the action doesn't declare is a failure, given to failed, as its side effect may have happened
  @Test
  public void undeclaredOutcomeOfExecuteGivesTheOutcomeOfFailed() {
    var action = action(_ -> Mono.just(new InputEvent<>(Misplaced, null)));
    assertEquals(Unanswered, outcome(action).eventType());
    assertInstanceOf(UndeclaredOutcome.class, failure);
    assertTrue(failure.getMessage().contains("Misplaced"), failure.getMessage());
    assertEquals(1, runs.get());
  }

  @Test
  public void noOutcomeStoredIfFailedGivesAnUndeclaredOutcome() {
    var action = action(Duration.ofMinutes(1), _ -> Mono.empty(), _ -> new InputEvent<>(Misplaced, null));
    var e = assertThrows(NoOutcomeStored.class, () -> outcome(action));
    assertTrue(e.getMessage().contains("Misplaced"), e.getMessage());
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

  /// An action the scheduler refuses, e.g. as its queue is full under load, is never started, so it is NotStarted, as
  /// its side effect certainly didn't happen, not a failure of the action, which may have done it, nor NotRun, as its
  /// timeout hadn't passed
  @Test
  public void actionTheSchedulerRefusesIsNotStarted() {
    var refused = new RejectedExecutionException("Full");
    Scheduler full = Schedulers.fromExecutor(_ -> {throw refused;});
    var action = action(_ -> Mono.just(new InputEvent<>(Answered, null)));
    var outcome = new ActionTrigger<>(action, null, EventLog.empty(UUID.randomUUID(), null), ZonedDateTime.now(clock))
        .trigger(clock, full)
        .block(Duration.ofSeconds(10));
    assertEquals(Unanswered, outcome.eventType());
    assertInstanceOf(NotStarted.class, failure);
    assertInstanceOf(RejectedExecutionException.class, failure.getCause());
    assertEquals(0, runs.get());
  }

  /// An outcome without an event type can't be stored, and is told as such, not as a failure of failed
  @Test
  public void noOutcomeStoredIfFailedGivesAnOutcomeWithoutAnEventType() {
    var action = action(Duration.ofMinutes(1), _ -> Mono.empty(), _ -> new InputEvent<>(null, null));
    var e = assertThrows(NoOutcomeStored.class, () -> outcome(action));
    assertNull(e.getCause());
    assertTrue(e.getMessage().contains("Action.failed gave an outcome without an event type"), e.getMessage());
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
