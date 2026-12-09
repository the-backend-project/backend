package com.github.thxmasj.backend.core.internal;

import com.github.thxmasj.backend.core.Action;
import com.github.thxmasj.backend.core.Action.NoOutcome;
import com.github.thxmasj.backend.core.Action.NotRun;
import com.github.thxmasj.backend.core.Event;
import com.github.thxmasj.backend.core.EventLog;
import com.github.thxmasj.backend.core.InputEvent;
import java.time.Clock;
import java.time.Duration;
import java.time.ZonedDateTime;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/// An action to run with its data, the log of its entity, and the timestamp of the event which triggered it, from which
/// its timeout is counted, null until the event is known (see [#triggeredBy])
public record ActionTrigger<T>(Action<T> action, T data, EventLog eventLog, ZonedDateTime triggeredAt) {

  public ActionTrigger(Action<T> action, T data, EventLog eventLog) {
    this(action, data, eventLog, null);
  }

  /// Runs the action, once, and gives its outcome: what it gives within its timeout, counted from the event which
  /// triggered it, or else the outcome of [Action#failed], which is given why there was none: the action's failure,
  /// [NoOutcome] if it completed empty, or a `TimeoutException` if its timeout passed, which cancels it. An action
  /// whose timeout has passed already, e.g. as the transaction of its event took that long to be stored, isn't run, so
  /// that its side effect isn't started only to be cancelled: its outcome is that of `failed`, given [NotRun]. Fails
  /// with a [NoOutcomeStored] if `failed` throws or returns null.
  ///
  /// Fails with an [IllegalStateException] if the event which triggered the action isn't known, which the state machine
  /// logs, as any failure of an action it runs.
  public Mono<InputEvent<?>> trigger(Clock clock) {
    return Mono.defer(() -> {
      if (triggeredAt == null)
        return Mono.error(new IllegalStateException("The action " + action.name() + " on " + eventLog.entityId() + " was triggered without the event which triggered it, so its timeout can't be counted"));
      Duration remaining = Duration.between(ZonedDateTime.now(clock), triggeredAt.plus(action.timeout()));
      // Not a retry: the action is run at most once. Deferred, so that an action throwing gives the outcome of failed,
      // and subscribed on a thread of its own, after the timeout's timer has started, so that the timeout bounds an
      // action which blocks before it gives its Mono, e.g. for an access token, and the thread which stored the
      // transaction isn't blocked.
      Mono<InputEvent<?>> outcome = remaining.isPositive() ?
          Mono.defer(() -> action.execute(data))
              .subscribeOn(Schedulers.boundedElastic())
              .switchIfEmpty(Mono.error(() -> new NoOutcome(action)))
              .timeout(remaining) :
          Mono.error(() -> new NotRun(action));
      return outcome.onErrorResume(this::failed);
    });
  }

  /// The outcome of [Action#failed] for the failure, or a [NoOutcomeStored] if it throws or returns null. The action's
  /// failure is told by its class only, here and in the [NoOutcomeStored], as its message may have data, e.g. the URI
  /// of a request, with its query and user info.
  private Mono<InputEvent<?>> failed(Throwable e) {
    String failure = e.getClass().getName();
    return Mono.<InputEvent<?>>fromSupplier(() -> action.failed(e))
        .doOnNext(outcome -> Debug.log("The action " + action.name() + " on " + eventLog.entityId() + " gave no outcome, so it is " + outcome.eventType().name() + ", that of its failure, a " + failure))
        .switchIfEmpty(Mono.error(() -> new NoOutcomeStored(action.name() + " gave no outcome, as it failed with a " + failure + ", and failed gave null for it", null)))
        .onErrorResume(
            f -> !(f instanceof NoOutcomeStored),
            f -> Mono.error(new NoOutcomeStored(action.name() + " gave no outcome, as it failed with a " + failure + ", and failed failed for it", f))
        );
  }

  /// The action gave no outcome, and [Action#failed] didn't give one either, so none is stored, and the entity waits
  /// for an event which doesn't come
  public static final class NoOutcomeStored extends RuntimeException {

    /// @param cause the exception `failed` threw, as it is, or null if it returned null
    NoOutcomeStored(String message, Throwable cause) {
      super(message + ", so none is stored", cause);
    }

  }

  public ActionTrigger<T> withEvent(Event<?> event) {
    return new ActionTrigger<>(action, data, eventLog.withNewEvent(event), triggeredAt);
  }

  /// The action trigger of the event, whose timestamp its timeout is counted from
  public ActionTrigger<T> triggeredBy(Event<?> event) {
    return new ActionTrigger<>(action, data, eventLog, event.timestamp());
  }

}
