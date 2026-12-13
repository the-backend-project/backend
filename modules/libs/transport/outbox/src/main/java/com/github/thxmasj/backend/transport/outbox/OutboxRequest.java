package com.github.thxmasj.backend.transport.outbox;

import static com.github.thxmasj.backend.core.EntitySelector.lastReferencing;
import static com.github.thxmasj.backend.core.IndexEntityType.referenceEventType;
import static com.github.thxmasj.backend.core.internal.EventTypes.eventTypesFor;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EntityId;
import com.github.thxmasj.backend.core.EntitySelector;
import com.github.thxmasj.backend.core.EventLog;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.IndexEntityType;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/// An outbox request, which dispatches messages of type `M`, e.g. HTTP requests, sent by its [Transport]. A request is
/// dispatched with its message by [#requestDispatched()], or, as part of a batch, with a [BatchedRequest] by
/// [#batchedRequestDispatched()]. The messages are created outside of it, by the dispatcher of the request, so that the
/// outbox request is independent of where it is used. See [Dispatcher] for ways to pair an outbox request with the
/// creator of its messages.
public sealed interface OutboxRequest<M> extends com.github.thxmasj.backend.core.EntityType permits AtLeastOnce, AtMostOnce {

  default List<EventType<?, ?>> eventTypes() {
    return transitions().values()
        .stream()
        .flatMap(tl -> tl.stream())
        .flatMap(t -> eventTypesFor(t).stream())
        .distinct()
        .toList();
  }

  EventType<M, ?> requestDispatched();

  /// Dispatches a request which belongs to a batch, which the request references.
  EventType<BatchedRequest<M>, ?> batchedRequestDispatched();

  /// The data type of the messages
  DataType<M> messageType();

  /// The message of the request, as it was dispatched
  M message(EventLog log);

  /// The last reply to the request that is stored, as stored, e.g. masked: the valid reply, as the reply parser made it,
  /// of a request accepted or rejected, or the reply itself if it wasn't valid. Empty if no reply is stored, e.g. as the
  /// request is in flight, also again after a redispatch, a reply rejecting it transiently is followed by a retry, or
  /// no reply came. For HTTP it is an
  /// `HttpResponse`, see `HttpOutbox.response(..)`.
  Optional<?> reply(EventLog log);

  /// Id of the request accepted event type, shared by all kinds of outbox requests so that a condition can refer to it
  /// without knowing which kind of request it is.
  UUID RequestAcceptedId = UUID.fromString("ee8e5913-a047-492c-ab16-55458ecb2930");

  /// The request accepted event type of any outbox request, agnostic to its input and output data types. Use it where
  /// only the identity of the event type matters, e.g. when stating the last event that satisfies a condition.
  static EventType<?, ?> requestAccepted() {
    return EventType.of("Request accepted", RequestAcceptedId, DataType.unknown(), DataType.unknown());
  }

  /// Id of the rollback dispatched event type, shared by all outbox requests that can be rolled back so that a
  /// condition can refer to it without knowing which kind of request it is.
  UUID RollbackDispatchedId = UUID.fromString("2cda741e-4447-4787-a5eb-46f0502e08ec");

  /// The rollback dispatched event type of any outbox request, agnostic to its input data type. Use it where only the
  /// identity of the event type matters, e.g. when stating the last event that satisfies a condition.
  static EventType<?, ?> rollbackDispatched() {
    return EventType.of("Rollback dispatched", RollbackDispatchedId, DataType.unknown(), DataType.none());
  }

  EventType<UUID, UUID> ProcessReferenced = referenceEventType("Process referenced", UUID.fromString("d5b264d9-bf81-4c1d-9d9b-93dd556d0f66"));
  EventType<UUID, UUID> BatchReferenced = referenceEventType("Batch referenced", UUID.fromString("18055445-263e-4c95-9610-1aa780f205d7"));

  IndexEntityType Index = IndexEntityType.of(
      "Index",
      UUID.fromString("06e6e5e6-f893-44f8-8239-3bff5cca1338"),
      ProcessReferenced,
      BatchReferenced
  );

  /// The request of the triggered outbox entity type that the process dispatched last, found by its
  /// [#ProcessReferenced] index, e.g. to send it again by [AtLeastOnce#requestRedispatched()]
  static EntitySelector dispatchedBy(EntityId processId) {
    return lastReferencing(ProcessReferenced, processId.value());
  }

  /// The input of a batched request: the message to dispatch, and the id of the batch which the request belongs to.
  record BatchedRequest<M>(M request, UUID batchId) {

    public BatchedRequest {
      Objects.requireNonNull(request);
      Objects.requireNonNull(batchId);
    }

    public static <M> DataType<BatchedRequest<M>> dataType(DataType<M> messageType) {
      return new BatchedRequestDataType<>(messageType);
    }

    private static final class BatchedRequestDataType<M> implements DataType<BatchedRequest<M>> {

      private final DataType<M> requestType;
      private final DataType<UUID> batchIdType = DataType.uuid();

      private BatchedRequestDataType(DataType<M> requestType) {
        this.requestType = requestType;
      }

      @Override
      public String name() {
        return "(" + requestType.name() + ", uuid)";
      }

      @Override
      public BatchedRequest<M> unmarshal(byte[] value) {
        List<byte[]> split = DataType.split(value);
        return new BatchedRequest<>(requestType.unmarshal(split.getFirst()), batchIdType.unmarshal(split.get(1)));
      }

      @Override
      public byte[] marshal(BatchedRequest<M> value) {
        return DataType.concat(requestType.marshal(value.request()), batchIdType.marshal(value.batchId()));
      }

      @Override
      public boolean equals(Object o) {
        return o instanceof BatchedRequestDataType<?> that && Objects.equals(requestType, that.requestType);
      }

      @Override
      public int hashCode() {
        return Objects.hashCode(requestType);
      }
    }
  }

}
