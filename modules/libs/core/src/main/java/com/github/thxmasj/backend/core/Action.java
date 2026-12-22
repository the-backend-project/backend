package com.github.thxmasj.backend.core;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeoutException;
import reactor.core.publisher.Mono;

/// A side effect run after the transaction of the event triggering it is stored, whose outcome is the entity's next
/// event. Every action gives exactly one outcome within its [#timeout()]: what [#execute] gives, or else what
/// [#failed] makes of why it gave none. An action is run at most once: it isn't run again if it gives no outcome.
public interface Action<T> {

  String name();

  /// The types of the events the action may give as its outcome, by [#execute] or by [#failed], e.g. those of a reply
  /// and of each failure. The state the transition taking the action leads to needs a transition accepting each of
  /// them. They tell what the outcome may lead to without running the action, e.g. what else may happen in the session
  /// of a request before it can be answered. An outcome of another type is refused: one [#execute] gives is a failure,
  /// given to [#failed] as an [UndeclaredOutcome], and one [#failed] gives isn't stored ([NoOutcomeStored]).
  List<EventType<?, ?>> outcomes();

  /// Runs the side effect, and gives its outcome, the entity's next event. Not to call `StateMachine#onEvent`: what
  /// the action leads to is its outcome, whose transition triggers events on other entities. If it fails, completes
  /// empty or doesn't give the outcome within the [#timeout()], the outcome is [#failed]'s: the [Mono] is cancelled
  /// when the timeout passes, so what it would have given later is discarded. If the timeout has passed already when
  /// the action is to run, e.g. as the transaction of the event triggering it took that long, it isn't run at all.
  ///
  /// @param timeLeft the time left until the timeout passes, when this is called, so that what the action waits for
  ///                 before its side effect, e.g. an access token, can give up in time, for the action to give an
  ///                 outcome which tells why, rather than be cancelled
  Mono<InputEvent<?>> execute(T data, Duration timeLeft);

  /// The outcome of the action when [#execute] gives none: it failed, completed empty ([NoOutcome]), gave one of a type
  /// which isn't among the [#outcomes()] ([UndeclaredOutcome]), didn't give one
  /// within the [#timeout()] (`java.util.concurrent.TimeoutException`), or wasn't run as the timeout had passed already
  /// ([NotRun], a `TimeoutException` too), or couldn't be started at all ([NotStarted]), so that its side effect
  /// certainly didn't happen in either case. The entity's state after the transition which triggered the action needs
  /// a transition accepting it. If this throws, returns null or gives an outcome of a type which isn't among the
  /// [#outcomes()], no outcome is stored, and the entity waits for an event which doesn't come.
  ///
  /// @param failure why [#execute] gave no outcome
  InputEvent<?> failed(Throwable failure);

  /// How long the action may take to give its outcome, counted from the timestamp of the event which triggered it. The
  /// action is cancelled when it has passed, and the outcome is [#failed]'s. Until then, an event triggered on the
  /// entity which its state rejects is tried again, as the outcome, the entity's next event, may take it to a state
  /// which accepts it. So is one triggered on an entity whose last event triggered the event running the action, e.g.
  /// a process waiting for the response to an outbox request it dispatched. That is for an event given to
  /// `StateMachine#onEvent`, or triggered by the outcome of an action, which is tried again for at most 10 s, not for
  /// one fired by a worker, of a delayed or conditional trigger, which isn't tried again. Positive and at most
  /// [#MAX_TIMEOUT], which a transition triggering the action checks when it is created.
  Duration timeout();

  /// The longest [#timeout()], 100 years, well within the nanoseconds the timer of the action counts in a `long`
  Duration MAX_TIMEOUT = Duration.ofDays(36_525);

  /// The failure given to [#failed] when the action isn't run, as its [#timeout()] had passed already when it was to
  /// run, e.g. as the transaction of the event triggering it took that long to be stored, or as it waited that long
  /// for a thread to run on. Unlike a timeout while it runs, its side effect certainly didn't happen.
  final class NotRun extends TimeoutException {

    public NotRun(Action<?> action) {
      super("The timeout of the action " + action.name() + " had passed before it was run, so it wasn't");
    }

  }

  /// The failure given to [#failed] when the action couldn't be started, before its [#timeout()] passed, e.g. as the
  /// scheduler to run it on refused it, under load. Its side effect certainly didn't happen.
  final class NotStarted extends RuntimeException {

    /// @param cause why it couldn't be started
    public NotStarted(Action<?> action, Throwable cause) {
      super("The action " + action.name() + " couldn't be started, as of a " + cause.getClass().getName(), cause);
    }

  }

  /// The action gave no outcome, and [#failed] didn't give one either, as it threw, returned null or gave one without
  /// an event type or of a type which isn't among the action's [#outcomes()], so none is stored, and the action's entity waits for an event which doesn't come, unless a delayed
  /// trigger moves it on. Told the listener by `Listener.actionFailed`. The action's failure is told by its class only,
  /// as its message may have data, e.g. the URI of a request, with its query and user info.
  final class NoOutcomeStored extends RuntimeException {

    private NoOutcomeStored(Action<?> action, Throwable failure, String what, Throwable cause) {
      super(
          "The action " + action.name() + " gave no outcome, as it failed with a " + failure.getClass().getName()
              + ", and Action.failed " + what + " for that, so none is stored",
          cause
      );
    }

    /// [#failed] threw, given the action's failure
    ///
    /// @param failure why the action gave no outcome, told by its class only
    /// @param cause   the exception [#failed] threw, as it is
    public static NoOutcomeStored threw(Action<?> action, Throwable failure, Throwable cause) {
      return new NoOutcomeStored(action, failure, "threw", cause);
    }

    /// [#failed] returned null, given the action's failure
    public static NoOutcomeStored returnedNull(Action<?> action, Throwable failure) {
      return new NoOutcomeStored(action, failure, "returned null", null);
    }

    /// [#failed] gave an outcome without an event type, given the action's failure
    public static NoOutcomeStored withoutEventType(Action<?> action, Throwable failure) {
      return new NoOutcomeStored(action, failure, "gave an outcome without an event type", null);
    }

    /// [#failed] gave an outcome of a type which isn't among the action's [#outcomes()], given the action's failure
    public static NoOutcomeStored undeclared(Action<?> action, Throwable failure, EventType<?, ?> eventType) {
      return new NoOutcomeStored(
          action,
          failure,
          "gave an outcome of the type " + eventType.name() + ", which isn't among the action's outcomes,",
          null
      );
    }

  }

  /// The failure given to [#failed] when [#execute] gives an outcome of a type which isn't among the [#outcomes()], or
  /// one without an event type. Its side effect may have happened.
  final class UndeclaredOutcome extends RuntimeException {

    /// @param eventType the type of the outcome, or null if it had none
    public UndeclaredOutcome(Action<?> action, EventType<?, ?> eventType) {
      super(
          "The action " + action.name() + " gave an outcome " +
              (eventType == null ? "without an event type" : "of the type " + eventType.name()) +
              ", which isn't among its outcomes"
      );
    }

  }

  /// The failure given to [#failed] when [#execute] completes empty
  final class NoOutcome extends RuntimeException {

    public NoOutcome(Action<?> action) {
      super("The action " + action.name() + " completed without an outcome");
    }

  }

}
