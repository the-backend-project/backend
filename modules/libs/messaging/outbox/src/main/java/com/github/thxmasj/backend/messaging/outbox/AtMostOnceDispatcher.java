package com.github.thxmasj.backend.messaging.outbox;

import java.util.function.BiFunction;
import java.util.function.Function;
import reactor.core.publisher.Mono;

/// A [Dispatcher] of requests to an [AtMostOnce] outbox request which can't be rolled back. See
/// [AtMostOnceWithRollbackDispatcher] for one which can.
public final class AtMostOnceDispatcher<X, M> extends BaseDispatcher<X, M, AtMostOnce<M, Void>> implements Dispatcher<X, M> {

  private AtMostOnceDispatcher(AtMostOnce<M, Void> outbox, BiFunction<DispatchContext, X, Mono<M>> inputCreator) {
    super(outbox, outbox.requestDispatched(), inputCreator);
  }

  public static <X, M> AtMostOnceDispatcher<X, M> of(AtMostOnce<M, Void> outbox, Function<X, M> inputCreator) {
    return reactive(outbox, BaseDispatcher.reactive(inputCreator));
  }

  /// A dispatcher with a creator which creates the input reactively, from the data and the context of the transition
  /// dispatching the request.
  public static <X, M> AtMostOnceDispatcher<X, M> reactive(
      AtMostOnce<M, Void> outbox,
      BiFunction<DispatchContext, X, Mono<M>> inputCreator
  ) {
    requireNoRollbackOutboxes(outbox);
    return new AtMostOnceDispatcher<>(outbox, inputCreator);
  }

}
