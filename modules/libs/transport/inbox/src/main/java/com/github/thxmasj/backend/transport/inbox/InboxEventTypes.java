package com.github.thxmasj.backend.transport.inbox;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EventReference;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.Tuples.Tuple2;
import com.github.thxmasj.backend.core.Tuples.Tuple3;
import java.util.UUID;

/// The event types of the requests of an inbox, typed on the messages, of type `M`, the replies, of type `R`, and the
/// refusals, of type `F`, of the transport receiving them. They are stored with the data types the transport gives,
/// e.g. as HTTP messages, and have the same names and ids whatever the transport, as an inbox request is an entity type
/// of its own. Made once by each transport with [#of], as the transitions of an entity type share its event types.
///
/// @param <M> the message
/// @param <R> the reply
/// @param <F> the refusal of an unauthorized message
public record InboxEventTypes<M, R, F>(
    EventType<M, Void> requestReceived,
    EventType<M, M> requestRouted,
    EventType<M, Void> rollbackRequestReceived,
    EventType<RoutedRequest<M, ?>, Void> requestValidated,
    EventType<RoutedRequest<M, ?>, Void> requestDispatched,
    EventType<Tuple3<String, UUID, M>, M> requestRejected,
    EventType<Tuple2<M, R>, M> duplicateRequestRejected,
    EventType<Tuple2<RoutedRequest<M, ?>, EventReference>, Tuple2<M, EventReference>> requestAccepted,
    EventType<Tuple3<String, RoutedRequest<M, ?>, EventReference>, M> rollbackRequestAccepted,
    ReplyEventType<Tuple2<String, EventReference>, R> requestCompleted,
    ReplyEventType<Tuple2<String, EventReference>, R> rollbackRequestCompleted,
    EventType<R, R> duplicatedRequestCompleted,
    ReplyEventType<Tuple2<String, EventReference>, R> invalidRequestCompleted,
    ReplyEventType<Tuple2<String, EventReference>, R> failedRequestCompleted,
    EventType<R, R> rejectedRequestCompleted,
    EventType<String, R> requestRejectedAsInvalid,
    EventType<F, R> requestRejectedAsUnauthorized,
    EventType<?, Void> requestAuthorizedOnce,
    EventType<?, Void> rollbackRequestAuthorizedOnce,
    EventType<RoutedRequest<M, ?>, Void> rollbackRequestValidated,
    EventType<F, R> requestRejectedAsReplayed,
    EventType<R, R> responseCreated,
    EventType<String, Void> requestRejectedAsUnroutable,
    EventType<String, R> badRequestResponseCreated
) {

  /// The event types of an inbox whose messages, replies and refusals are stored with the data types
  public static <M, R, F> InboxEventTypes<M, R, F> of(DataType<M> messageType, DataType<R> replyType, DataType<F> refusalType) {
    return new InboxEventTypes<>(
        EventType.of(
            "Request received",
            UUID.fromString("e55c0077-eddd-4840-b880-2bf0ace4468a"),
            messageType,
            DataType.none()
        ),
        // The message is routed to the inbox request matching it
        EventType.of(
            "Request routed",
            UUID.fromString("5b0d7e3c-2a6f-4f81-9c4e-7d1a8b2e6f39"),
            messageType
        ),
        EventType.of(
            "Rollback request received",
            UUID.fromString("c2e94f17-6b3a-4d58-a0e1-3f7c5b9d2a84"),
            messageType,
            DataType.none()
        ),
        // A valid message of an inbox request with a message id, which is claimed before it is dispatched. It is never
        // stored, as one of the outcomes of the claim always is.
        EventType.of(
            "Request validated",
            UUID.fromString("d4f5f8e7-ab7a-4f20-ac7a-dda94d790c1f"),
            DataType.unknown(),
            DataType.none()
        ),
        EventType.of(
            "Request dispatched",
            UUID.fromString("8a6c2d4f-1e3b-4a97-b5d8-0c9e7f2a1b63"),
            DataType.unknown(),
            DataType.none()
        ),
        EventType.of(
            "Request rejected",
            UUID.fromString("46106429-3c44-45cd-be04-5eb341c8f381"),
            DataType.tuple(DataType.string(), DataType.json(UUID.class), messageType),
            messageType
        ),
        EventType.of(
            "Duplicate request rejected",
            UUID.fromString("304f5036-4ae6-406a-9512-f217e34e542b"),
            DataType.tuple(messageType, replyType),
            messageType
        ),
        EventType.of(
            "Request accepted",
            UUID.fromString("9615c3fb-4f15-47f5-b5d3-6149a6164d70"),
            DataType.unknown(),
            DataType.tuple(messageType, DataType.eventReference())
        ),
        EventType.of(
            "Rollback request accepted",
            UUID.fromString("abd02d03-8bdc-4bea-9135-214f31489965"),
            DataType.unknown(),
            messageType
        ),
        new ReplyEventType<>(
            "Request completed",
            UUID.fromString("fa608cc7-9a2b-42ec-ab83-5207ab3978a0"),
            DataType.tuple(DataType.string(), DataType.eventReference()),
            replyType
        ),
        new ReplyEventType<>(
            "Rollback request completed",
            UUID.fromString("57fd7951-b922-42ff-99ed-6752f1d23024"),
            DataType.tuple(DataType.string(), DataType.eventReference()),
            replyType
        ),
        EventType.of(
            "Duplicated request completed",
            UUID.fromString("c448eb33-b5de-4201-9d58-55b9767727b6"),
            replyType
        ),
        new ReplyEventType<>(
            "Invalid request completed",
            UUID.fromString("6bc64696-3b9e-4897-b9d0-de3abf567685"),
            DataType.tuple(DataType.string(), DataType.eventReference()),
            replyType
        ),
        new ReplyEventType<>(
            "Failed request completed",
            UUID.fromString("4ea0817f-c153-4fbb-a09a-ffcd5e8d6960"),
            DataType.tuple(DataType.string(), DataType.eventReference()),
            replyType
        ),
        EventType.of(
            "Rejected request completed",
            UUID.fromString("887a0173-1847-4e5d-b529-3c25e1f8a5d1"),
            replyType,
            replyType
        ),
        // The message's body, message id or entity id is invalid
        EventType.of(
            "Request rejected as invalid",
            UUID.fromString("e7a1c94b-3d2f-4b86-9f05-2a8d6c1e7b40"),
            DataType.string(),
            replyType
        ),
        EventType.of(
            "Request rejected as unauthorized",
            UUID.fromString("3a204b0b-2740-4b61-bdfa-4149c819be04"),
            refusalType,
            replyType
        ),
        // A message authorized by a credential which may be used once, whose id is claimed before it is dispatched. It
        // is never stored, as one of the outcomes of the claim always is.
        EventType.of(
            "Request authorized once",
            UUID.fromString("b8f1d3a6-7c2e-4a59-b4d0-1e6a9c3f7b25"),
            DataType.unknown(),
            DataType.none()
        ),
        // A rollback authorized by a credential which may be used once, whose id is claimed before the rollback is
        // handled, as for a request. It is never stored.
        EventType.of(
            "Rollback request authorized once",
            UUID.fromString("7e3a9c51-2f84-4d6b-9a17-c5e0b8d4f236"),
            DataType.unknown(),
            DataType.none()
        ),
        // A rollback found valid and authorized by the entity of the request it rolls back, which is handled without
        // being validated again. It is never stored, as one of the outcomes of the rollback always is.
        EventType.of(
            "Rollback request validated",
            UUID.fromString("3b6f2d8e-9a41-4c57-b8e3-6d0c4a9f1e72"),
            DataType.unknown(),
            DataType.none()
        ),
        // The credential the message is authorized by was used before, by this message or another, which its client
        // doesn't do, so it may have been stolen
        EventType.of(
            "Request rejected as replayed",
            UUID.fromString("4c7a2e91-d6b3-4f08-a5e2-9b1d7f3c6a84"),
            refusalType,
            replyType
        ),
        // The reply of a request, given the routing of the inbox
        EventType.of(
            "Response created",
            UUID.fromString("2387a6a5-a483-428d-839f-26b5fe485247"),
            replyType,
            replyType
        ),
        // The message matches no inbox request
        EventType.of(
            "Request rejected as unroutable",
            UUID.fromString("9b6a57f8-8d3b-46b4-aeef-d8864f19fe13"),
            DataType.string(),
            DataType.none()
        ),
        // The reply of a message matching no inbox request
        EventType.of(
            "Bad request response created",
            UUID.fromString("a8225270-6a22-4f1f-ae17-5b5519d46df1"),
            DataType.string(),
            replyType
        )
    );
  }
}
