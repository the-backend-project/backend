package com.github.thxmasj.backend.core.internal;

import com.github.thxmasj.backend.core.Action;
import com.github.thxmasj.backend.core.Action.NoOutcome;
import com.github.thxmasj.backend.core.Action.NoOutcomeStored;
import com.github.thxmasj.backend.core.Action.NotRun;
import com.github.thxmasj.backend.core.Action.NotStarted;
import com.github.thxmasj.backend.core.Action.UndeclaredOutcome;
import com.github.thxmasj.backend.core.Event;
import com.github.thxmasj.backend.core.EventLog;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.InputEvent;
import static java.util.Objects.requireNonNull;

import java.time.Clock;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import reactor.core.Exceptions;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

/// An action to run with its data, the log of its entity, and the timestamp of the event which triggered it, from which
/// its timeout is counted, that of the transition triggering the action
public record ActionTrigger<T>(Action<T> action, T data, EventLog eventLog, ZonedDateTime triggeredAt) {

  public ActionTrigger {
    requireNonNull(triggeredAt, "the timestamp of the event which triggered the action");
  }

  /// Runs the action, once, and gives its outcome: what it gives within its timeout, counted from the event which
  /// triggered it, or else the outcome of [Action#failed], which is given why there was none: the action's failure,
  /// [NoOutcome] if it completed empty, [UndeclaredOutcome] if it gave one of a type which isn't among its
  /// [Action#outcomes()], or a `TimeoutException` if its timeout passed, which cancels it. An action
  /// whose timeout has passed already, e.g. as the transaction of its event took that long to be stored, isn't run, so
  /// that its side effect isn't started only to be cancelled: its outcome is that of `failed`, given [NotRun], as it is
  /// for an action whose timeout passes while it waits for a thread to run on. One which can't be started at all, e.g.
  /// as the scheduler refuses it, is given [NotStarted]. The action is given the time left until its timeout passes, by
  /// the timer which cancels it. Fails with a [NoOutcomeStored] if `failed` throws, returns null or gives an outcome
  /// without an event type or of a type which isn't among the action's outcomes.
  public Mono<InputEvent<?>> trigger(Clock clock) {
    return trigger(clock, Schedulers.boundedElastic());
  }

  /// As [#trigger(Clock)], running the action on the scheduler
  Mono<InputEvent<?>> trigger(Clock clock, Scheduler scheduler) {
    return Mono.defer(() -> {
      ZonedDateTime deadline = triggeredAt.plus(action.timeout());
      Duration remaining = Duration.between(ZonedDateTime.now(clock), deadline);
      // When the timeout's timer, started right after, cancels the action, by the clock the timer counts with, which
      // the time left the action is given is counted from, whatever the clock of the state machine does meanwhile
      long cancelledAt = System.nanoTime() + remaining.toNanos();
      // Whether the action was run, or given up before it was, as the timeout passed while it waited for a thread, so
      // that it is either run or told NotRun, never both
      var run = new AtomicReference<Boolean>();
      // Not a retry: the action is run at most once. Deferred, so that an action throwing gives the outcome of failed,
      // and subscribed on a thread of its own, after the timeout's timer has started, so that the timeout bounds an
      // action which blocks before it gives its Mono, e.g. for an access token, and the thread which stored the
      // transaction isn't blocked.
      Mono<InputEvent<?>> outcome = remaining.isPositive() ?
          Mono.defer(() -> run.compareAndSet(null, true)
                  ? action.execute(data, Duration.ofNanos(cancelledAt - System.nanoTime()))
                  : Mono.<InputEvent<?>>never())
              .subscribeOn(scheduler)
              .switchIfEmpty(Mono.error(() -> new NoOutcome(action)))
              .<InputEvent<?>>flatMap(o -> declared(o.eventType())
                  ? Mono.just(o)
                  : Mono.error(new UndeclaredOutcome(action, o.eventType())))
              .timeout(remaining) :
          Mono.error(() -> new NotRun(action));
      // A failure before the action started, its timeout passing while it waited for a thread or the scheduler refusing
      // it, is NotRun or NotStarted, as its side effect certainly didn't happen
      return outcome.onErrorResume(e -> failed(
          e instanceof NotRun || !run.compareAndSet(null, false) ? e
              : e instanceof TimeoutException ? new NotRun(action)
              : new NotStarted(action, e)
      ));
    });
  }

  /// The outcome of [Action#failed] for the failure, or a [NoOutcomeStored] if it throws, returns null or gives an
  /// outcome without an event type or of a type which isn't among the action's outcomes. The action's failure is told by its class only, here and in the [NoOutcomeStored],
  /// as its message may have data, e.g. the URI of a request, with its query and user info.
  private Mono<InputEvent<?>> failed(Throwable e) {
    String failure = e.getClass().getName();
    InputEvent<?> outcome;
    try {
      outcome = action.failed(e);
    } catch (Throwable f) {
      Exceptions.throwIfJvmFatal(f);
      return Mono.error(NoOutcomeStored.threw(action, e, f));
    }
    if (outcome == null)
      return Mono.error(NoOutcomeStored.returnedNull(action, e));
    if (outcome.eventType() == null)
      return Mono.error(NoOutcomeStored.withoutEventType(action, e));
    if (!declared(outcome.eventType()))
      return Mono.error(NoOutcomeStored.undeclared(action, e, outcome.eventType()));
    Debug.log("The action " + action.name() + " on " + eventLog.entityId() + " gave no outcome, so it is "
        + outcome.eventType().name() + ", that of its failure, a " + failure);
    return Mono.just(outcome);
  }

  /// Whether the type is among the outcomes the action declares, told by its id
  private boolean declared(EventType<?, ?> eventType) {
    return eventType != null && action.outcomes().stream().anyMatch(declared -> declared.id().equals(eventType.id()));
  }

  public ActionTrigger<T> withEvent(Event<?> event) {
    return new ActionTrigger<>(action, data, eventLog.withNewEvent(event), triggeredAt);
  }

}
