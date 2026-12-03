package com.github.thxmasj.backend.core;

import java.time.Duration;
import java.util.Optional;
import reactor.core.publisher.Mono;

public interface Action<T> {

  String name();

  Mono<InputEvent<?>> execute(T data);

  /// How long the action may take to give its outcome, counted from the event which triggered it, or empty if it has
  /// no timeout. Until then, an event triggered on the entity which its state rejects is triggered again, for at most
  /// 10 s, as the outcome, the entity's next event, may take it to a state which accepts it.
  Optional<Duration> timeout();

}
