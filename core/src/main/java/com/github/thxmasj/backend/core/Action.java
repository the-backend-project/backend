package com.github.thxmasj.backend.core;

import java.time.Duration;
import reactor.core.publisher.Mono;

public interface Action<T> {

  String name();

  Mono<InputEvent<?>> execute(T data);

  /// How long the action may take to give its outcome, counted from the event which triggered it. Until then, an event
  /// triggered on the entity which its state rejects is tried again, as the outcome, the entity's next event, may take
  /// it to a state which accepts it. So is one triggered on an entity whose last event triggered the event running the
  /// action, e.g. a process waiting for the response to an outbox request it dispatched. An event given to
  /// `StateMachine#onEvent`, or triggered by the outcome of an action, is tried again for at most 10 s. A trigger fired
  /// by a worker is fired again until the timeout has passed, however long it is, after delays growing to at most
  /// 10 s. An action which gives no outcome, e.g. a notification whose [#execute] completes empty, has
  /// [Duration#ZERO], so that such an event is rejected at once. Never null, which a transition triggering the action
  /// checks when it is created.
  Duration timeout();

}
