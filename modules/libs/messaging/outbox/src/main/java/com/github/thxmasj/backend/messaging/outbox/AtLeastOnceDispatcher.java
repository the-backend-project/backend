package com.github.thxmasj.backend.messaging.outbox;

import com.github.thxmasj.backend.core.EventType;
import java.util.function.BiFunction;
import java.util.function.Function;
import reactor.core.publisher.Mono;

/// A [Dispatcher] of requests to an [AtLeastOnce] outbox request.
public final class AtLeastOnceDispatcher<X, M> extends BaseDispatcher<X, M, AtLeastOnce<M>> implements Dispatcher<X, M> {

  private final AtLeastOnce<M> atLeastOnce;

  private AtLeastOnceDispatcher(AtLeastOnce<M> outbox, BiFunction<DispatchContext, X, Mono<M>> inputCreator) {
    super(outbox, outbox.requestDispatched(), inputCreator);
    this.atLeastOnce = outbox;
  }

  public static <X, M> AtLeastOnceDispatcher<X, M> of(AtLeastOnce<M> outbox, Function<X, M> inputCreator) {
    return reactive(outbox, BaseDispatcher.reactive(inputCreator));
  }

  /// A dispatcher with a creator which creates the input reactively, from the data and the context of the transition
  /// dispatching the request.
  public static <X, M> AtLeastOnceDispatcher<X, M> reactive(
      AtLeastOnce<M> outbox,
      BiFunction<DispatchContext, X, Mono<M>> inputCreator
  ) {
    return new AtLeastOnceDispatcher<>(outbox, inputCreator);
  }

  /// Sends an accepted or dead request again, as a retry would, on the entity selected by
  /// [OutboxRequest#dispatchedBy]. See [AtLeastOnce#requestRedispatched()].
  public EventType<Void, M> requestRedispatched() {
    return atLeastOnce.requestRedispatched();
  }

}
