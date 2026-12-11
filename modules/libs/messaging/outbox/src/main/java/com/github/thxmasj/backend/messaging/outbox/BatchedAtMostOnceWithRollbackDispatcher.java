package com.github.thxmasj.backend.messaging.outbox;

import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.Tuples.Tuple2;
import com.github.thxmasj.backend.messaging.outbox.OutboxRequest.BatchedRequest;
import java.util.function.BiFunction;
import java.util.function.Function;
import reactor.core.publisher.Mono;

/// A [Dispatcher] of requests to an [AtMostOnce] outbox request which can be rolled back, with data of type `Y`, and
/// whose requests are dispatched as part of batches.
///
/// Besides the creator of the input, it has the creator of the rollback messages, which creates them from the
/// data the rollback is dispatched with (of type `Y`) and the request being rolled back. The rollback requests are
/// dispatched to the rollback outboxes with their messages, or as part of batches with a [BatchedRequest].
///
/// As the rollback message can only be created where the request being rolled back is, i.e. in the rollback
/// transition of the outbox request, the rollback message creator is part of the transitions of the outbox request.
/// The outbox request of the dispatcher, see [#outbox()], is therefore a copy of the one it is created with, with the
/// rollback message creator (see [AtMostOnce#withRollback(BiFunction)]). Requests are triggered on that copy, and it
/// is the one the state machine runs.
public final class BatchedAtMostOnceWithRollbackDispatcher<X, M, Y> extends BaseDispatcher<X, BatchedRequest<M>, AtMostOnce<M, ?>>
    implements DispatcherWithRollback<X, BatchedRequest<M>, Y> {

  /// @param outbox the outbox request with the rollback message creator
  private <RM> BatchedAtMostOnceWithRollbackDispatcher(
      AtMostOnce<M, RM> outbox,
      BiFunction<DispatchContext, X, Mono<BatchedRequest<M>>> inputCreator
  ) {
    super(outbox, outbox.batchedRequestDispatched(), inputCreator);
  }

  public static <X, M, Y, RM> BatchedAtMostOnceWithRollbackDispatcher<X, M, Y> of(
      AtMostOnce<M, RM> outbox,
      Function<X, BatchedRequest<M>> inputCreator,
      BiFunction<DispatchContext, Tuple2<Y, M>, Mono<RM>> rollbackMessageCreator
  ) {
    return reactive(outbox, BaseDispatcher.reactive(inputCreator), rollbackMessageCreator);
  }

  /// A dispatcher with a creator which creates the input reactively, from the data and the context of the transition
  /// dispatching the request.
  public static <X, M, Y, RM> BatchedAtMostOnceWithRollbackDispatcher<X, M, Y> reactive(
      AtMostOnce<M, RM> outbox,
      BiFunction<DispatchContext, X, Mono<BatchedRequest<M>>> inputCreator,
      BiFunction<DispatchContext, Tuple2<Y, M>, Mono<RM>> rollbackMessageCreator
  ) {
    requireRollbackOutboxes(outbox);
    return new BatchedAtMostOnceWithRollbackDispatcher<>(outbox.<Y>withRollback(rollbackMessageCreator), inputCreator);
  }

  /// A dispatcher with the rollback requests dispatched as part of batches.
  public static <X, M, Y, RM> BatchedAtMostOnceWithRollbackDispatcher<X, M, Y> ofBatchedRollback(
      AtMostOnce<M, RM> outbox,
      Function<X, BatchedRequest<M>> inputCreator,
      BiFunction<DispatchContext, Tuple2<Y, M>, Mono<BatchedRequest<RM>>> rollbackMessageCreator
  ) {
    return reactiveBatchedRollback(outbox, BaseDispatcher.reactive(inputCreator), rollbackMessageCreator);
  }

  /// A dispatcher with the rollback requests dispatched as part of batches, and with a creator which creates the input
  /// reactively, from the data and the context of the transition dispatching the request.
  public static <X, M, Y, RM> BatchedAtMostOnceWithRollbackDispatcher<X, M, Y> reactiveBatchedRollback(
      AtMostOnce<M, RM> outbox,
      BiFunction<DispatchContext, X, Mono<BatchedRequest<M>>> inputCreator,
      BiFunction<DispatchContext, Tuple2<Y, M>, Mono<BatchedRequest<RM>>> rollbackMessageCreator
  ) {
    requireRollbackOutboxes(outbox);
    return new BatchedAtMostOnceWithRollbackDispatcher<>(outbox.<Y>withBatchedRollback(rollbackMessageCreator), inputCreator);
  }

  @Override
  public EventType<Y, Void> rollbackDispatched() {
    return outbox().rollbackDispatched();
  }

}
