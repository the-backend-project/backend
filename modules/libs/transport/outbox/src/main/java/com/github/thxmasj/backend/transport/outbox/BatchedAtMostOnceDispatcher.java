package com.github.thxmasj.backend.transport.outbox;

import com.github.thxmasj.backend.transport.outbox.OutboxRequest.BatchedRequest;
import java.util.function.BiFunction;
import java.util.function.Function;
import reactor.core.publisher.Mono;

/// A [Dispatcher] of requests to an [AtMostOnce] outbox request which can't be rolled back, as part of batches. See
/// [BatchedAtMostOnceWithRollbackDispatcher] for one which can be rolled back. A request which isn't stored
/// ([AtMostOnce.NotStored]) can't be batched, as a batch is assembled across sessions.
public final class BatchedAtMostOnceDispatcher<X, M> extends BaseDispatcher<X, BatchedRequest<M>, AtMostOnce<M, Void>> implements Dispatcher<X, BatchedRequest<M>> {

  private BatchedAtMostOnceDispatcher(AtMostOnce<M, Void> outbox, BiFunction<DispatchContext, X, Mono<BatchedRequest<M>>> inputCreator) {
    super(outbox, outbox.batchedRequestDispatched(), inputCreator);
  }

  public static <X, M> BatchedAtMostOnceDispatcher<X, M> of(AtMostOnce<M, Void> outbox, Function<X, BatchedRequest<M>> inputCreator) {
    return reactive(outbox, BaseDispatcher.reactive(inputCreator));
  }

  /// A dispatcher with a creator which creates the input reactively, from the data and the context of the transition
  /// dispatching the request.
  public static <X, M> BatchedAtMostOnceDispatcher<X, M> reactive(
      AtMostOnce<M, Void> outbox,
      BiFunction<DispatchContext, X, Mono<BatchedRequest<M>>> inputCreator
  ) {
    requireNoRollbackOutboxes(outbox);
    if (outbox instanceof AtMostOnce.NotStored<?>)
      throw new IllegalArgumentException(
          outbox.name() + " isn't stored, so it can't be batched, as a batch is assembled across sessions. Use an " +
          "AtMostOnceDispatcher."
      );
    return new BatchedAtMostOnceDispatcher<>(outbox, inputCreator);
  }

}
