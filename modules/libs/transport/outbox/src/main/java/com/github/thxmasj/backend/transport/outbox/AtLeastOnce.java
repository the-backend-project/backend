package com.github.thxmasj.backend.transport.outbox;

import static com.github.thxmasj.backend.core.EntitySelector.entityId;
import static com.github.thxmasj.backend.core.EntitySelector.newEntityId;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static com.github.thxmasj.backend.core.Tuples.tuple;
import static com.github.thxmasj.backend.transport.outbox.AtLeastOnce.States.Accepted;
import static com.github.thxmasj.backend.transport.outbox.AtLeastOnce.States.Compensating;
import static com.github.thxmasj.backend.transport.outbox.AtLeastOnce.States.Dead;
import static com.github.thxmasj.backend.transport.outbox.AtLeastOnce.States.InFlight;
import static com.github.thxmasj.backend.transport.outbox.AtLeastOnce.States.Intermediate;
import static com.github.thxmasj.backend.transport.outbox.EventTypes.TimeoutExpired;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EventLog;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.Severity;
import com.github.thxmasj.backend.core.State;
import com.github.thxmasj.backend.core.TransitionModel;
import com.github.thxmasj.backend.core.TransitionModelBuilder.TransitionContext;
import com.github.thxmasj.backend.core.Tuples.Tuple2;
import com.github.thxmasj.backend.core.Validated;
import com.github.thxmasj.backend.core.internal.Memoized;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;

/// An outbox request which sends its message until it is accepted, or its attempts run out, with messages of type `M`.
/// It is built by an [AtLeastOnceBuilder], e.g. the one of a transport such as HTTP.
///
/// The message is sent again if it certainly wasn't sent, may have been sent but no reply came, or was rejected
/// transiently, after the backoff, as long as an attempt is available. A message which is sent again may overtake one
/// dispatched after it, so the outbox doesn't keep the order of the messages of a process: a consumer which needs it
/// orders them, e.g. by the event number of the dispatching transition (see [DispatchContext#eventNumber()]), which the
/// message carries.
public final class AtLeastOnce<M> implements OutboxRequest<M> {

  private final String name;
  private final UUID id;
  private final Shape<M, ?, ?, ?> shape;
  private final Memoized<Map<State, List<TransitionModel<?, ?>>>> transitions;

  /// What an at-least-once request is: its messages and replies, how they are sent, the process it is of, its callback,
  /// how its replies are handled and when it is sent again
  ///
  /// @param <W> the type of the replies of the transport
  /// @param <V> the type of the valid replies, as the reply parser makes them of the replies
  record Shape<M, W, V, S>(
      DataType<M> messageType,
      DataType<W> replyType,
      DataType<V> validReplyType,
      BiFunction<TransitionContext<Void>, M, M> repeatMessageCreator,
      SendAction<M, W> send,
      com.github.thxmasj.backend.core.EntityType processType,
      Callback<V, S> onSuccess,
      BiFunction<M, W, Validated<V>> replyParser,
      Predicate<V> isAccepted,
      Predicate<V> isFailureTransient,
      Predicate<Tuple2<W, String>> isRejectedByInvalidReply,
      Predicate<Tuple2<W, String>> isFailureByInvalidReplyTransient,
      Predicate<RetryContext> isAttemptAvailable,
      Function<RetryContext, Duration> backoffAlgorithm,
      ShapeEventTypes<M, W, V> eventTypes
  ) {

    Shape(
        DataType<M> messageType,
        DataType<W> replyType,
        DataType<V> validReplyType,
        BiFunction<TransitionContext<Void>, M, M> repeatMessageCreator,
        SendAction<M, W> send,
        com.github.thxmasj.backend.core.EntityType processType,
        Callback<V, S> onSuccess,
        BiFunction<M, W, Validated<V>> replyParser,
        Predicate<V> isAccepted,
        Predicate<V> isFailureTransient,
        Predicate<Tuple2<W, String>> isRejectedByInvalidReply,
        Predicate<Tuple2<W, String>> isFailureByInvalidReplyTransient,
        Predicate<RetryContext> isAttemptAvailable,
        Function<RetryContext, Duration> backoffAlgorithm
    ) {
      this(
          messageType,
          replyType,
          validReplyType,
          repeatMessageCreator,
          send,
          processType,
          onSuccess,
          replyParser,
          isAccepted,
          isFailureTransient,
          isRejectedByInvalidReply,
          isFailureByInvalidReplyTransient,
          isAttemptAvailable,
          backoffAlgorithm,
          ShapeEventTypes.of(messageType, replyType, validReplyType)
      );
    }

    Function<TransitionContext<Void>, RetryContext> retry() {
      return c -> new RetryContext(
          c.log().created(),
          c.timestamp(),
          attempts(c.log())
      );
    }

    long attempts(EventLog log) {
      return log.count(eventTypes.retryScheduled()) + 1;
    }

    Duration inflightTimeout() {
      return send.inflightTimeout();
    }

    /// The message and the process id of the dispatched request, whether batched or not.
    Tuple2<M, UUID> dispatched(EventLog log) {
      return log.one(eventTypes.requestDispatched(), eventTypes.batchedRequestDispatched());
    }

    /// Made once, as the transitions of an entity type share its event types. The intermediate event types are
    /// `validReply`, `invalidReply` and `invalidReplyAndRejected`, which choose another, e.g. one of the leaves
    /// `requestAccepted` and `invalidReplyAndUnknown`.
    record ShapeEventTypes<M, W, V>(
        EventType<RetryContext, Void> retryScheduled,
        EventType<Void, Void> attemptsExhausted,
        EventType<M, Tuple2<M, UUID>> requestDispatched,
        EventType<BatchedRequest<M>, Tuple2<M, UUID>> batchedRequestDispatched,
        EventType<Void, M> requestRedispatched,
        EventType<V, Tuple2<V, Boolean>> validReply,
        EventType<V, V> requestReceivedAndRejected,
        EventType<Void, V> requestReceivedAndRejectedTransiently,
        EventType<V, V> requestReceivedAndRejectedPermanently,
        EventType<Tuple2<W, String>, W> invalidReplyAndRejectedPermanently,
        EventType<V, V> requestAccepted,
        EventType<Tuple2<W, String>, Tuple2<W, String>> invalidReply,
        EventType<Tuple2<W, String>, W> invalidReplyAndRejected,
        EventType<Void, W> invalidReplyAndRejectedTransiently,
        EventType<Void, W> invalidReplyAndUnknown
    ) {

      static <M, W, V> ShapeEventTypes<M, W, V> of(
          DataType<M> messageType,
          DataType<W> replyType,
          DataType<V> validReplyType
      ) {
        return new ShapeEventTypes<>(
            EventType.of(
                "Retry scheduled",
                UUID.fromString("e6d6331f-5891-4d97-b699-ffe0dcf9d6cb"),
                DataType.json(RetryContext.class),
                DataType.none()
            ),
            EventType.of(
                "Attempts exhausted",
                UUID.fromString("19a29ca5-6021-41e7-b247-74fd3b8389dd")
            ),
            EventType.of(
                "Request dispatched",
                UUID.fromString("736f1f23-dba8-467e-a503-a9e2c516197e"),
                messageType,
                DataType.tuple(messageType, DataType.uuid())
            ),
            EventType.of(
                "Batched request dispatched",
                UUID.fromString("a0f1c0d9-3d55-4a0e-9a8f-5d3a6d9c2b71"),
                BatchedRequest.dataType(messageType),
                DataType.tuple(messageType, DataType.uuid())
            ),
            EventType.of(
                "Request redispatched",
                UUID.fromString("a4be4a1a-2b51-42f5-851d-ea3d74504633"),
                DataType.none(),
                messageType
            ),
            EventType.of(
                "Valid reply received",
                UUID.fromString("c9fcf4d6-95f8-418f-aa6b-c3d987d3a3c3"),
                DataType.unknown(),
                DataType.unknown()
            ),
            EventType.of(
                "Request rejected",
                UUID.fromString("5362567f-792e-4f8a-81d6-3b201d44d3f0"),
                DataType.unknown(),
                validReplyType
            ),
            EventType.of(
                "Request rejected transiently",
                UUID.fromString("bcdf93f4-657d-4b26-b165-74279a5ea477"),
                DataType.unknown(),
                validReplyType
            ),
            EventType.of(
                "Request rejected permanently",
                UUID.fromString("94b1169f-8e09-45d5-bdff-cae9b146db30"),
                DataType.unknown(),
                validReplyType
            ),
            EventType.of(
                "Invalid reply received, request rejected permanently",
                UUID.fromString("94eca92d-a229-4aa9-bc02-48260fa1bbf0"),
                DataType.unknown(),
                replyType
            ),
            EventType.of(
                "Request accepted",
                RequestAcceptedId,
                validReplyType,
                validReplyType
            ),
            EventType.of(
                "Invalid reply received",
                UUID.fromString("3bd020c3-caf8-4a9b-a10c-d818f98a6de7"),
                DataType.unknown()
            ),
            EventType.of(
                "Invalid reply received, request rejected",
                UUID.fromString("402f9bf4-855c-4383-ac54-3375f9d156d1"),
                DataType.unknown(),
                replyType
            ),
            EventType.of(
                "Invalid reply received, request rejected transiently",
                UUID.fromString("9f121370-4b8d-4a08-a7ef-30555c1e1f48"),
                DataType.unknown(),
                replyType
            ),
            EventType.of(
                "Invalid reply received with unknown status",
                UUID.fromString("ecfb2c9d-178b-4c3e-b09e-c580e09b01b4"),
                DataType.unknown(),
                replyType
            )
        );
      }
    }
  }

  @Override
  public EventType<M, ?> requestDispatched() {
    return shape.eventTypes().requestDispatched();
  }

  @Override
  public EventType<BatchedRequest<M>, ?> batchedRequestDispatched() {
    return shape.eventTypes().batchedRequestDispatched();
  }

  /// Sends the request again, when it has been accepted or is dead, as a retry would: what the repeat message creator
  /// makes of the dispatched message, checked by the transport. The request is in flight again, with the inflight
  /// timeout and the retries of the first attempt, which count from when it was dispatched. If it is accepted, the
  /// success callback is triggered unless the request was accepted before, and if it is rejected permanently or its
  /// attempts run out, it is dead. Select the request by [OutboxRequest#dispatchedBy].
  public EventType<Void, M> requestRedispatched() {
    return shape.eventTypes().requestRedispatched();
  }

  @Override
  public DataType<M> messageType() {
    return shape.messageType();
  }

  @Override
  public M message(EventLog log) {
    return shape.dispatched(log).t1();
  }

  /// The last reply stored, unless the request has been redispatched since, as it is then in flight again. A request
  /// given up as its attempts ran out has none, as the transient rejection or the reply of unknown status leading
  /// there isn't stored.
  @Override
  public Optional<?> reply(EventLog log) {
    var eventTypes = shape.eventTypes();
    return EventLogs.lastType(log, List.of(
            eventTypes.requestAccepted(),
            eventTypes.requestReceivedAndRejectedPermanently(),
            eventTypes.invalidReplyAndRejectedPermanently(),
            eventTypes.requestRedispatched()
        ))
        .filter(type -> !type.id().equals(eventTypes.requestRedispatched().id()))
        .flatMap(log::lastIfExists);
  }

  /// The number of the attempt the request is at: the first attempt and the retries scheduled since, which decide
  /// whether another attempt is available. A redispatch on demand doesn't count, as it sends the request again with
  /// the retries of the first attempt (see [#requestRedispatched()]).
  public long attempts(EventLog log) {
    return shape.attempts(log);
  }

  /// The message sent again by the last redispatch, as the repeat message creator made it, whether by a retry or on
  /// demand (see [#requestRedispatched()]). Empty if the request hasn't been redispatched.
  public Optional<M> redispatchedMessage(EventLog log) {
    return log.lastIfExists(shape.eventTypes().requestRedispatched());
  }

  /// Whether a retry is scheduled, which redispatches the request after the backoff. When it is due isn't in the event
  /// log but in the delayed trigger of the request, which a test reads with `TestApi.delayedTrigger(entityId)`.
  public boolean redispatchScheduled(EventLog log) {
    var eventTypes = shape.eventTypes();
    return EventLogs.lastType(log, List.of(eventTypes.retryScheduled(), eventTypes.requestRedispatched()))
        .filter(type -> type.id().equals(eventTypes.retryScheduled().id()))
        .isPresent();
  }

  public record RetryContext(
      ZonedDateTime enqueueTime,
      ZonedDateTime now,
      long attemptNumber
  ) {}

  /// An at-least-once request of the shape, which [AtLeastOnceBuilder] builds
  AtLeastOnce(String name, UUID id, Shape<M, ?, ?, ?> shape) {
    this.name = name;
    this.id = id;
    this.shape = shape;
    this.transitions = new Memoized<>(this::createTransitions, "transitions of " + name);
  }

  /// The message is sent again after the backoff if an attempt is available, and given up otherwise
  private TransitionModel<Void, Void> retryTransition(EventType<Void, Void> failure, Shape<M, ?, ?, ?> shape) {
    return onEvent(failure).to(Intermediate)
        .assemble(shape.retry())
        .when(shape.isAttemptAvailable())
        .then(retryScheduledTransition(shape), d -> d)
        .otherwise(attemptsExhaustedTransition(shape), _ -> null);
  }

  private TransitionModel<RetryContext, Void> retryScheduledTransition(Shape<M, ?, ?, ?> shape) {
    return onEvent(shape.eventTypes().retryScheduled()).to(Compensating)
        .assembleInput()
        .trigger(shape.eventTypes().requestRedispatched()).after(shape.backoffAlgorithm())
        .output();
  }

  private <W, V, S> Map<State, List<TransitionModel<?, ?>>> inflightTransitions(Shape<M, W, V, S> shape) {
    var inFlight = new ArrayList<TransitionModel<?, ?>>();
    // A message which certainly wasn't sent, or may have been, is sent again alike
    for (EventType<Void, Void> failure : shape.send().notSent())
      inFlight.add(retryTransition(failure, shape));
    for (EventType<Void, Void> failure : shape.send().maybeSent())
      inFlight.add(retryTransition(failure, shape));
    inFlight.add(
        onEvent(shape.send().replyReceived()).to(Intermediate)
            .assemble(c -> tuple(c.input(), shape.replyParser().apply(shape.dispatched(c.log()).t1(), c.input())))
            .when(d -> d.t2().isValid())
            .then(validReplyTransition(shape), d -> d.t2().validValue())
            .otherwise(
                onEvent(shape.eventTypes().invalidReply()).to(Intermediate)
                    .assembleInput()
                    .when(shape.isRejectedByInvalidReply())
                    .then(
                        onEvent(shape.eventTypes().invalidReplyAndRejected()).to(Dead)
                            .assembleInput()
                            .when(shape.isFailureByInvalidReplyTransient())
                            .then(
                                onEvent(shape.eventTypes().invalidReplyAndRejectedTransiently()).to(Intermediate)
                                    .assemble(shape.retry())
                                    .when(shape.isAttemptAvailable())
                                    .then(retryScheduledTransition(shape), d -> d)
                                    .otherwise(attemptsExhaustedTransition(shape), _ -> null),
                                _ -> null
                            )
                            .otherwise(
                                onEvent(shape.eventTypes().invalidReplyAndRejectedPermanently()).to(Dead)
                                    .severity(Severity.Error)
                                    .assembleInput()
                                    .output(d -> d.t1())
                            )
                    )
                    .otherwise(
                        onEvent(shape.eventTypes().invalidReplyAndUnknown()).to(Intermediate)
                            .assemble(shape.retry())
                            .when(shape.isAttemptAvailable())
                            .then(retryScheduledTransition(shape), d -> d)
                            .otherwise(attemptsExhaustedTransition(shape), _ -> null),
                        _ -> null
                    ),
                d -> tuple(d.t1(), d.t2().invalidReason())
            )
    );
    return Map.of(
        InFlight, inFlight,
        Compensating, List.of(redispatchTransition(shape)),
        Intermediate, List.of(),
        Accepted, List.of(redispatchTransition(shape)),
        Dead, List.of(redispatchTransition(shape))
    );
  }

  /// The request is sent again, as the repeat message creator makes it of the dispatched message, whether by a retry or
  /// on demand when it has been accepted or given up
  private TransitionModel<Void, M> redispatchTransition(Shape<M, ?, ?, ?> shape) {
    return onEvent(shape.eventTypes().requestRedispatched()).to(InFlight)
        .assemble(c -> shape.repeatMessageCreator().apply(c, shape.dispatched(c.log()).t1()))
        .trigger(shape.send()).with(d -> shape.send().message(d))
        .trigger(TimeoutExpired).after(_ -> shape.inflightTimeout())
        .output(d -> d);
  }

  /// The request is given up, as no attempt is available
  private TransitionModel<Void, Void> attemptsExhaustedTransition(Shape<M, ?, ?, ?> shape) {
    return onEvent(shape.eventTypes().attemptsExhausted()).to(Dead).severity(Severity.Error).output();
  }

  private <W, V, S> TransitionModel<V, Tuple2<V, Boolean>> validReplyTransition(Shape<M, W, V, S> shape) {
    return onEvent(shape.eventTypes().validReply()).to(Intermediate)
            .assemble(c -> tuple(c.input(), c.log().exists(shape.eventTypes().requestAccepted())))
            .when(d -> shape.isAccepted().test(d.t1()) && !d.t2())
            .then(requestAcceptedTransition(shape), d -> d.t1())
            // A redispatched accepted request is accepted again without the success callback, which the process has had
            .when(d -> shape.isAccepted().test(d.t1()))
            .then(requestAcceptedAgainTransition(shape), d -> d.t1())
            .otherwise(requestReceivedAndRejectedTransition(shape), d -> d.t1());
  }

  private <W, V, S> TransitionModel<V, V> requestAcceptedTransition(Shape<M, W, V, S> shape) {
    return shape.onSuccess() != null ?
        onEvent(shape.eventTypes().requestAccepted()).to(Accepted)
            .assemble(c -> tuple(c.input(), shape.dispatched(c.log()).t2()))
            .trigger(shape.onSuccess().eventType())
            .with(d -> shape.onSuccess().dataAdapter().apply(d.t1()))
            .on(shape.processType())
            .identifiedBy(d -> entityId(d.t2()))
            .output(d -> d.t1().t1()) :
        onEvent(shape.eventTypes().requestAccepted()).to(Accepted)
            .assembleInput()
            .output(d -> d);
  }

  private <W, V, S> TransitionModel<V, V> requestAcceptedAgainTransition(Shape<M, W, V, S> shape) {
    return onEvent(shape.eventTypes().requestAccepted()).to(Accepted)
        .assembleInput()
        .output(d -> d);
  }

  private <W, V, S> TransitionModel<V, V> requestReceivedAndRejectedTransition(Shape<M, W, V, S> shape) {
    return onEvent(shape.eventTypes().requestReceivedAndRejected()).to(Intermediate)
        .assembleInput()
        .when(shape.isFailureTransient())
        .then(
            onEvent(shape.eventTypes().requestReceivedAndRejectedTransiently()).to(Intermediate)
                .assemble(shape.retry())
                .when(shape.isAttemptAvailable())
                .then(retryScheduledTransition(shape), d -> d)
                .otherwise(attemptsExhaustedTransition(shape), _ -> null),
            _ -> null
        )
        .otherwise(
            onEvent(shape.eventTypes().requestReceivedAndRejectedPermanently()).to(Dead).severity(Severity.Error)
                .assembleInput()
                .output(d -> d)
        );
  }

  @Override
  public String name() {
    return name;
  }

  @Override
  public UUID id() {
    return id;
  }

  /// The transitions, created when they are first asked for
  @Override
  public Map<State, List<TransitionModel<?, ?>>> transitions() {
    return transitions.get();
  }

  private Map<State, List<TransitionModel<?, ?>>> createTransitions() {
    var transitions = new java.util.HashMap<>(inflightTransitions(shape));
    transitions.put(Begin, List.of(
        onEvent(shape.eventTypes().requestDispatched()).to(InFlight)
            .assemble(c -> tuple(
                c.input(),
                c.triggerEvent(), // process id
                c.entityId() // my id
            ))

            .trigger(ProcessReferenced)
            .with(d -> d.t2().entityId())
            .on(Index)
            .identifiedBy(d -> newEntityId(d.t3()))

            .trigger(shape.send())
            .with(d -> shape.send().message(d.t1().t1()))

            .trigger(TimeoutExpired)
            .after(_ -> shape.inflightTimeout())

            .output(d -> tuple(d.t1().t1(), d.t1().t2().entityId())),
        onEvent(shape.eventTypes().batchedRequestDispatched()).to(InFlight)
            .assemble(c -> tuple(
                c.input().request(),
                c.triggerEvent(), // process id
                c.entityId(), // my id
                c.input().batchId()
            ))

            .trigger(ProcessReferenced)
            .with(d -> d.t2().entityId())
            .on(Index)
            .identifiedBy(d -> newEntityId(d.t3()))

            .trigger(BatchReferenced)
            .with(d -> d.t1().t4())
            .on(Index)
            .identifiedBy(d -> entityId(d.t1().t3()))

            .trigger(shape.send())
            .with(d -> shape.send().message(d.t1().t1().t1()))

            .trigger(TimeoutExpired)
            .after(_ -> shape.inflightTimeout())

            .output(d -> tuple(d.t1().t1().t1(), d.t1().t1().t2().entityId()))
    ));
    return Map.copyOf(transitions);
  }

  @Override
  public String toString() {
    return name;
  }

  public enum States implements State {
    InFlight,
    Accepted,
    Compensating,
    /// The request is given up, so the events leading here are of severity [Severity#Error]. It can be redispatched on
    /// demand, e.g. from a backoffice handling the requests given up.
    Dead
  }

}
