package com.github.thxmasj.backend.core;

import java.time.Duration;
import reactor.core.publisher.Mono;

public interface Action<T> {

  String name();

  Mono<InputEvent<?>> execute(T data);

  /// How long the action may take to give its outcome, counted from the event which triggered it. Until then, an event
  /// triggered on the entity which its state rejects is triggered again, as the outcome, the entity's next event, may
  /// take it to a state which accepts it. 1.5 s by default.
  default Duration timeout() {
    return Duration.ofMillis(1500);
  }

}
