package com.github.thxmasj.backend.messaging.outbox;

import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.messaging.outbox.OutboxRequest.BatchedRequest;
import java.util.function.BiFunction;
import java.util.function.Function;
import reactor.core.publisher.Mono;

/// A [Dispatcher] of requests to an [AtLeastOnce] outbox request, as part of batches.
public final class BatchedAtLeastOnceDispatcher<X, M> extends BaseDispatcher<X, BatchedRequest<M>, AtLeastOnce<M>> implements Dispatcher<X, BatchedRequest<M>> {

  private final AtLeastOnce<M> atLeastOnce;

  private BatchedAtLeastOnceDispatcher(AtLeastOnce<M> outbox, BiFunction<DispatchContext, X, Mono<BatchedRequest<M>>> inputCreator) {
    super(outbox, outbox.batchedRequestDispatched(), inputCreator);
    this.atLeastOnce = outbox;
  }

  public static <X, M> BatchedAtLeastOnceDispatcher<X, M> of(AtLeastOnce<M> outbox, Function<X, BatchedRequest<M>> inputCreator) {
    return reactive(outbox, BaseDispatcher.reactive(inputCreator));
  }

  /// A dispatcher with a creator which creates the input reactively, from the data and the context of the transition
  /// dispatching the request.
  public static <X, M> BatchedAtLeastOnceDispatcher<X, M> reactive(
      AtLeastOnce<M> outbox,
      BiFunction<DispatchContext, X, Mono<BatchedRequest<M>>> inputCreator
  ) {
    return new BatchedAtLeastOnceDispatcher<>(outbox, inputCreator);
  }

  /// Sends an accepted or dead request again, as a retry would, on the entity selected by
  /// [OutboxRequest#dispatchedBy]. See [AtLeastOnce#requestRedispatched()].
  public EventType<Void, M> requestRedispatched() {
    return atLeastOnce.requestRedispatched();
  }

}
