package com.github.thxmasj.backend.core.internal;

import com.github.thxmasj.backend.core.Action;
import com.github.thxmasj.backend.core.Action.NoOutcome;
import com.github.thxmasj.backend.core.Event;
import com.github.thxmasj.backend.core.EventLog;
import com.github.thxmasj.backend.core.InputEvent;
import java.time.Clock;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.concurrent.TimeoutException;
import reactor.core.publisher.Mono;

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
  /// that its side effect isn't started only to be cancelled: its outcome is that of `failed`. Empty if `failed` throws
  /// or returns null, which is logged.
  ///
  /// Fails with an [IllegalStateException], which is logged, if the event which triggered the action isn't known.
  public Mono<InputEvent<?>> trigger(Clock clock) {
    return Mono.defer(() -> {
      if (triggeredAt == null) {
        var e = new IllegalStateException("The action " + action.name() + " on " + eventLog.entityId() + " was triggered without the event which triggered it, so its timeout can't be counted");
        Debug.log("ERROR: " + e.getMessage(), e);
        return Mono.error(e);
      }
      Duration remaining = Duration.between(ZonedDateTime.now(clock), triggeredAt.plus(action.timeout()));
      // Not a retry: the action is run at most once. Deferred, so that an action throwing gives the outcome of failed.
      Mono<InputEvent<?>> outcome = remaining.isPositive() ?
          Mono.defer(() -> action.execute(data))
              .switchIfEmpty(Mono.error(() -> new NoOutcome(action)))
              .timeout(remaining) :
          Mono.error(() -> new TimeoutException("The timeout of the action " + action.name() + " had passed before it was run"));
      return outcome.onErrorResume(this::failed);
    });
  }

  /// The outcome of [Action#failed] for the failure, or empty if it throws or returns null
  private Mono<InputEvent<?>> failed(Throwable e) {
    return Mono.<InputEvent<?>>fromSupplier(() -> action.failed(e))
        .doOnNext(outcome -> Debug.log("The action " + action.name() + " on " + eventLog.entityId() + " gave no outcome, so it is " + outcome.eventType().name() + ", that of its failure: " + e))
        .switchIfEmpty(Mono.defer(() -> {
          Debug.log("ERROR: The action " + action.name() + " on " + eventLog.entityId() + " gave no outcome, and null for its failure, so none is stored", e);
          return Mono.empty();
        }))
        .onErrorResume(f -> {
          if (f != e)
            f.addSuppressed(e);
          Debug.log("ERROR: The action " + action.name() + " on " + eventLog.entityId() + " gave no outcome, and failed to give one for its failure, so none is stored", f);
          return Mono.empty();
        });
  }

  public ActionTrigger<T> withEvent(Event<?> event) {
    return new ActionTrigger<>(action, data, eventLog.withNewEvent(event), triggeredAt);
  }

  /// The action trigger of the event, whose timestamp its timeout is counted from
  public ActionTrigger<T> triggeredBy(Event<?> event) {
    return new ActionTrigger<>(action, data, eventLog, event.timestamp());
  }

}
