package com.github.thxmasj.backend.transport.outbox;

import static com.github.thxmasj.backend.core.EntitySelector.entityId;
import static com.github.thxmasj.backend.core.EntitySelector.entityIdFromSession;
import static com.github.thxmasj.backend.core.EntitySelector.newEntityId;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static com.github.thxmasj.backend.core.Tuples.tuple;
import static com.github.thxmasj.backend.transport.outbox.AtMostOnce.States.Accepted;
import static com.github.thxmasj.backend.transport.outbox.AtMostOnce.States.Failed;
import static com.github.thxmasj.backend.transport.outbox.AtMostOnce.States.InFlight;
import static com.github.thxmasj.backend.transport.outbox.AtMostOnce.States.Intermediate;
import static com.github.thxmasj.backend.transport.outbox.AtMostOnce.States.RolledBack;
import static com.github.thxmasj.backend.transport.outbox.AtMostOnce.States.Unknown;
import static com.github.thxmasj.backend.transport.outbox.EventTypes.TimeoutExpired;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EventLog;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.Severity;
import com.github.thxmasj.backend.core.State;
import com.github.thxmasj.backend.core.TransitionModel;
import com.github.thxmasj.backend.core.TransitionModelBuilder.TransitionContext;
import com.github.thxmasj.backend.core.Tuples.Tuple2;
import com.github.thxmasj.backend.core.Validated;
import com.github.thxmasj.backend.core.internal.Memoized;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import reactor.core.publisher.Mono;

/// An outbox request which is dispatched at most once, with messages of type `M`. It is built by an
/// [AtMostOnceBuilder], e.g. the one of a transport such as HTTP. It can be rolled back by rollback outboxes with
/// messages of type `RM`. The rollback message is created by a rollback message creator, from the data the rollback is
/// dispatched with and the message being rolled back. Like the creator of the message, it is kept outside the outbox
/// request; it is given to [#withRollback(BiFunction)] or [#withBatchedRollback(BiFunction)], e.g. by a [Dispatcher],
/// which give a copy of the outbox request with the transitions rolling back with it.
///
/// An outbox request built with `notStored()` of its builder is a [NotStored] one, an entity of the session only.
public sealed class AtMostOnce<M, RM> implements OutboxRequest<M> permits AtMostOnce.NotStored {

  private final String name;
  private final UUID id;
  private final AtLeastOnce<RM> rollbackOnAcceptedOutbox;
  private final AtLeastOnce<RM> rollbackOnUnknownOutbox;
  private final Shape<?, ?, ?, ?, ?, ?, ?, M, ?, ?> shape;
  /// The creators of the rollback outboxes, given this, which a copy creates its own rollback outboxes with
  private final Function<AtMostOnce<M, RM>, AtLeastOnce<RM>> rollbackOnAcceptedOutboxSupplier;
  private final Function<AtMostOnce<M, RM>, AtLeastOnce<RM>> rollbackOnUnknownOutboxSupplier;
  private final Function<AtMostOnce<M, RM>, Map<State, List<TransitionModel<?, ?>>>> transitionsCreator;
  /// The transitions, which are kept once the rollback outboxes they trigger on are created, and so null until then
  private final Memoized<Map<State, List<TransitionModel<?, ?>>>> transitions;
  /// Made once, as the transitions share it, of any data type, see [#rollbackDispatched()]
  private final EventType<?, Void> rollbackDispatched = EventType.of(
      "Rollback dispatched",
      RollbackDispatchedId,
      DataType.unknown(),
      DataType.none()
  );
  /// The copies with rollback message creators, see [#withRollback(BiFunction)]
  private final Map<CopyKey, AtMostOnce<M, RM>> copies = new HashMap<>();

  /// The callbacks of the outcomes of a request, events triggered on the entity of the process which dispatched it
  ///
  /// @param onNotSent               the message certainly wasn't sent
  /// @param onNoReply               the message may have been sent, but no reply came
  /// @param onSuccess               the reply is valid and accepts the message
  /// @param onFailure               the reply is valid and rejects the message
  /// @param onValidReplyUnknown     the reply is valid, but neither accepts nor rejects the message
  /// @param onInvalidReplyRejection the reply isn't valid, and rejects the message
  /// @param onInvalidReplyUnknown   the reply isn't valid, and doesn't tell whether the message was accepted
  record Callbacks<T1, T2, T3, T4, T5, T6, T7, W, V>(
      Callback<EntityType, T1> onNotSent,
      Callback<EntityType, T2> onNoReply,
      Callback<V, T3> onSuccess,
      Callback<V, T4> onFailure,
      Callback<V, T7> onValidReplyUnknown,
      Callback<Tuple2<W, String>, T5> onInvalidReplyRejection,
      Callback<Tuple2<W, String>, T6> onInvalidReplyUnknown
  ) {}

  /// How a reply is parsed, and what its outcome is
  record ReplyRules<M, W, V>(
      BiFunction<M, W, Validated<V>> replyParser,
      Predicate<V> isAccepted,
      Predicate<V> isRejected,
      Predicate<Tuple2<W, String>> isRejectedByInvalidReply
  ) {}

  /// What is masked of the messages and replies in the event log
  ///
  /// @param message    the message as stored
  /// @param reply      a reply as stored, when it isn't valid
  /// @param validReply a valid reply as stored
  record Masking<M, W, V>(UnaryOperator<M> message, UnaryOperator<W> reply, UnaryOperator<V> validReply) {

    static <M, W, V> Masking<M, W, V> none() {
      return new Masking<>(UnaryOperator.identity(), UnaryOperator.identity(), UnaryOperator.identity());
    }
  }

  /// What an at-most-once request is: its messages and replies, how they are sent, the process it is of, its
  /// callbacks, how its replies are handled and what is masked of it in the event log
  record Shape<T1, T2, T3, T4, T5, T6, T7, M, W, V>(
      DataType<M> messageType,
      SendAction<M, W> send,
      EntityType processType,
      Callbacks<T1, T2, T3, T4, T5, T6, T7, W, V> callbacks,
      ReplyRules<M, W, V> rules,
      Masking<M, W, V> masking,
      ShapeEventTypes<M, W, V> eventTypes
  ) {

    /// The message and the process id of the dispatched request, whether batched or not.
    Tuple2<M, UUID> dispatched(EventLog log) {
      return log.one(eventTypes.requestDispatched(), eventTypes.batchedRequestDispatched());
    }

    /// Made once, as the transitions of an entity type share its event types. The intermediate event types are
    /// `validReply` and `invalidReply`, which choose one of the leaves: `requestAccepted`, `validReplyAndRejected`,
    /// `validReplyAndUnknown`, `invalidReplyAndRejected` and `invalidReplyAndUnknown`.
    record ShapeEventTypes<M, W, V>(
        EventType<M, Tuple2<M, UUID>> requestDispatched,
        EventType<BatchedRequest<M>, Tuple2<M, UUID>> batchedRequestDispatched,
        EventType<V, V> validReply,
        EventType<Tuple2<W, String>, Tuple2<W, String>> invalidReply,
        EventType<V, V> requestAccepted,
        EventType<V, V> validReplyAndRejected,
        EventType<V, V> validReplyAndUnknown,
        EventType<Tuple2<W, String>, W> invalidReplyAndRejected,
        EventType<Tuple2<W, String>, W> invalidReplyAndUnknown
    ) {

      static <M, W, V> ShapeEventTypes<M, W, V> of(
          DataType<M> messageType,
          DataType<W> replyType,
          DataType<V> validReplyType
      ) {
        return new ShapeEventTypes<>(
            EventType.of(
                "Request dispatched",
                UUID.fromString("3f22bfef-dcb4-4560-8b88-6b5040433319"),
                messageType,
                DataType.tuple(messageType, DataType.uuid())
            ),
            EventType.of(
                "Batched request dispatched",
                UUID.fromString("6c2e8f4b-1a7d-4f3e-b5c9-8e0d2a4f6b13"),
                BatchedRequest.dataType(messageType),
                DataType.tuple(messageType, DataType.uuid())
            ),
            EventType.of(
                "Valid reply received",
                UUID.fromString("c9fcf4d6-95f8-418f-aa6b-c3d987d3a3c3"),
                validReplyType,
                validReplyType
            ),
            EventType.of(
                "Invalid reply received",
                UUID.fromString("3bd020c3-caf8-4a9b-a10c-d818f98a6de7"),
                DataType.tuple(replyType, DataType.string()),
                DataType.tuple(replyType, DataType.string())
            ),
            EventType.of(
                "Request accepted",
                RequestAcceptedId,
                validReplyType,
                validReplyType
            ),
            EventType.of(
                "Request rejected",
                UUID.fromString("5362567f-792e-4f8a-81d6-3b201d44d3f0"),
                validReplyType,
                validReplyType
            ),
            EventType.of(
                "Valid reply received with unknown status",
                UUID.fromString("0059d0cc-e7ec-4f84-beb0-1870d00937d2"),
                validReplyType,
                validReplyType
            ),
            EventType.of(
                "Request rejected",
                UUID.fromString("402f9bf4-855c-4383-ac54-3375f9d156d1"),
                DataType.tuple(replyType, DataType.string()),
                replyType
            ),
            EventType.of(
                "Invalid reply received with unknown status",
                UUID.fromString("ecfb2c9d-178b-4c3e-b09e-c580e09b01b4"),
                DataType.tuple(replyType, DataType.string()),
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

  /// Rolls this request back with data of type `RI`. The rollback request is dispatched by the rollback on accepted
  /// entity type if this request was accepted, and by the rollback on unknown entity type if its outcome is unknown.
  @SuppressWarnings("unchecked")
  public <RI> EventType<RI, Void> rollbackDispatched() {
    return (EventType<RI, Void>) rollbackDispatched;
  }

  @Override
  public DataType<M> messageType() {
    return shape.messageType();
  }

  @Override
  public M message(EventLog log) {
    return shape.dispatched(log).t1();
  }

  @Override
  public Optional<?> reply(EventLog log) {
    var eventTypes = shape.eventTypes();
    return EventLogs.last(log, List.of(
        eventTypes.requestAccepted(),
        eventTypes.validReplyAndRejected(),
        eventTypes.validReplyAndUnknown(),
        eventTypes.invalidReplyAndRejected(),
        eventTypes.invalidReplyAndUnknown()
    ));
  }

  public AtLeastOnce<RM> rollbackOnAcceptedOutbox() {
    return rollbackOnAcceptedOutbox;
  }

  public AtLeastOnce<RM> rollbackOnUnknownOutbox() {
    return rollbackOnUnknownOutbox;
  }

  /// An at-most-once request of the shape, which [AtMostOnceBuilder] builds, with the rollback outboxes created by the
  /// suppliers, given the outbox request, or none if a supplier is null
  AtMostOnce(
      String name,
      UUID id,
      Shape<?, ?, ?, ?, ?, ?, ?, M, ?, ?> shape,
      Function<AtMostOnce<M, RM>, AtLeastOnce<RM>> rollbackOnAcceptedOutboxSupplier,
      Function<AtMostOnce<M, RM>, AtLeastOnce<RM>> rollbackOnUnknownOutboxSupplier
  ) {
    this.name = name;
    this.id = id;
    this.transitionsCreator = outbox -> outbox instanceof NotStored<?> ?
        outbox.notStoredTransitions(outbox.shape) :
        outbox.transitions(
            outbox.shape,
            AtLeastOnce::requestDispatched,
            (_, _) -> Mono.error(new IllegalStateException(
                name + " has no rollback message creator. Use the outbox request of its Dispatcher."
            ))
        );
    this.shape = shape;
    this.rollbackOnAcceptedOutboxSupplier = rollbackOnAcceptedOutboxSupplier;
    this.rollbackOnUnknownOutboxSupplier = rollbackOnUnknownOutboxSupplier;
    this.rollbackOnAcceptedOutbox = rollbackOnAcceptedOutboxSupplier != null ? rollbackOnAcceptedOutboxSupplier.apply(this) : null;
    this.rollbackOnUnknownOutbox = rollbackOnUnknownOutboxSupplier != null ? rollbackOnUnknownOutboxSupplier.apply(this) : null;
    this.transitions = new Memoized<>(this::createTransitions, "transitions of " + name);
  }

  /// A copy of the outbox request, with the same name and id, whose transitions are created by the given creator. Its
  /// rollback outboxes are created by the creators of the outbox request, given the copy, so that they are of the copy.
  private AtMostOnce(
      AtMostOnce<M, RM> outbox,
      Function<AtMostOnce<M, RM>, Map<State, List<TransitionModel<?, ?>>>> transitionsCreator
  ) {
    this.name = outbox.name;
    this.id = outbox.id;
    this.transitionsCreator = transitionsCreator;
    this.shape = outbox.shape;
    this.rollbackOnAcceptedOutboxSupplier = outbox.rollbackOnAcceptedOutboxSupplier;
    this.rollbackOnUnknownOutboxSupplier = outbox.rollbackOnUnknownOutboxSupplier;
    this.rollbackOnAcceptedOutbox = rollbackOnAcceptedOutboxSupplier != null ? rollbackOnAcceptedOutboxSupplier.apply(this) : null;
    this.rollbackOnUnknownOutbox = rollbackOnUnknownOutboxSupplier != null ? rollbackOnUnknownOutboxSupplier.apply(this) : null;
    this.transitions = new Memoized<>(this::createTransitions, "transitions of " + name);
  }

  /// The message certainly wasn't sent: the request failed, and the process is told by `onNotSent`
  private TransitionModel<Void, Void> notSentTransition(
      EventType<Void, Void> failure,
      Shape<?, ?, ?, ?, ?, ?, ?, M, ?, ?> shape
  ) {
    return failureTransition(failure, Failed, Severity.Warning, shape.callbacks().onNotSent(), shape);
  }

  /// The message may have been sent, but no reply came: the outcome is unknown, and the process is told by `onNoReply`
  private TransitionModel<Void, Void> maybeSentTransition(
      EventType<Void, Void> failure,
      Shape<?, ?, ?, ?, ?, ?, ?, M, ?, ?> shape
  ) {
    return failureTransition(failure, Unknown, Severity.Info, shape.callbacks().onNoReply(), shape);
  }

  private <T> TransitionModel<Void, Void> failureTransition(
      EventType<Void, Void> failure,
      States to,
      Severity severity,
      Callback<EntityType, T> callback,
      Shape<?, ?, ?, ?, ?, ?, ?, M, ?, ?> shape
  ) {
    return callback != null ?
        onEvent(failure).to(to).severity(severity)
            .assemble(c -> tuple(c.log().entityType(), shape.dispatched(c.log()).t2()))
            .trigger(callback.eventType())
            .with(d -> callback.dataAdapter().apply(d.t1()))
            .on(shape.processType())
            .identifiedBy(d -> entityId(d.t2()))
            .output() :
        onEvent(failure).to(to).severity(severity).output();
  }

  /// The transitions from `InFlight` on the outcome of the send, which tell the process by the callbacks
  private <T1, T2, T3, T4, T5, T6, T7, W, V> List<TransitionModel<?, ?>> outcomeTransitions(
      Shape<T1, T2, T3, T4, T5, T6, T7, M, W, V> shape
  ) {
    var outcomes = new ArrayList<TransitionModel<?, ?>>();
    for (EventType<Void, Void> failure : shape.send().notSent())
      outcomes.add(notSentTransition(failure, shape));
    for (EventType<Void, Void> failure : shape.send().maybeSent())
      outcomes.add(maybeSentTransition(failure, shape));
    outcomes.add(
        onEvent(shape.send().replyReceived()).to(Intermediate)
            .assemble(c -> tuple(c.input(), shape.rules().replyParser().apply(shape.dispatched(c.log()).t1(), c.input())))
            .when(d -> d.t2().isValid())
            .then(
                onEvent(shape.eventTypes().validReply()).to(Intermediate)
                    .assembleInput()
                    .when(shape.rules().isAccepted())
                    .then(
                        shape.callbacks().onSuccess() != null ?
                            onEvent(shape.eventTypes().requestAccepted()).to(Accepted)
                                .assembleInput()
                                .trigger(shape.callbacks().onSuccess().eventType())
                                .with(shape.callbacks().onSuccess().dataAdapter())
                                .on(shape.processType())
                                .identifiedBy(entityIdFromSession())
                                .output(d -> d.t1()).masked(shape.masking().validReply()) :
                            onEvent(shape.eventTypes().requestAccepted()).to(Accepted)
                                .assembleInput()
                                .output(d -> d).masked(shape.masking().validReply())
                    )
                    .when(shape.rules().isRejected())
                    .then(
                        shape.callbacks().onFailure() != null ?
                            onEvent(shape.eventTypes().validReplyAndRejected()).to(Failed)
                                .assembleInput()
                                .trigger(shape.callbacks().onFailure().eventType())
                                .with(shape.callbacks().onFailure().dataAdapter())
                                .on(shape.processType())
                                .identifiedBy(entityIdFromSession())
                                .output(d -> d.t1()).masked(shape.masking().validReply()) :
                            onEvent(shape.eventTypes().validReplyAndRejected()).to(Failed)
                                .assembleInput()
                                .output(d -> d).masked(shape.masking().validReply())
                    )
                    .otherwise(
                        shape.callbacks().onValidReplyUnknown() != null ?
                            onEvent(shape.eventTypes().validReplyAndUnknown()).to(Unknown)
                                .assembleInput()
                                .trigger(shape.callbacks().onValidReplyUnknown().eventType())
                                .with(shape.callbacks().onValidReplyUnknown().dataAdapter())
                                .on(shape.processType())
                                .identifiedBy(entityIdFromSession())
                                .output(d -> d.t1()).masked(shape.masking().validReply()) :
                            onEvent(shape.eventTypes().validReplyAndUnknown()).to(Unknown)
                                .assembleInput()
                                .output(d -> d).masked(shape.masking().validReply())
                    ),
                d -> d.t2().validValue()
            ).otherwise(
                onEvent(shape.eventTypes().invalidReply()).to(Intermediate)
                    .assembleInput()
                    .when(shape.rules().isRejectedByInvalidReply())
                    .then(
                        shape.callbacks().onInvalidReplyRejection() != null ?
                            onEvent(shape.eventTypes().invalidReplyAndRejected()).to(Failed)
                                .assembleInput()
                                .trigger(shape.callbacks().onInvalidReplyRejection().eventType())
                                .with(shape.callbacks().onInvalidReplyRejection().dataAdapter())
                                .on(shape.processType())
                                .identifiedBy(entityIdFromSession())
                                .output(d -> d.t1().t1()).masked(shape.masking().reply()) :
                            onEvent(shape.eventTypes().invalidReplyAndRejected()).to(Failed)
                                .assembleInput()
                                .output(d -> d.t1()).masked(shape.masking().reply())
                    )
                    .otherwise(
                        shape.callbacks().onInvalidReplyUnknown() != null ?
                            onEvent(shape.eventTypes().invalidReplyAndUnknown()).to(Unknown)
                                .assembleInput()
                                .trigger(shape.callbacks().onInvalidReplyUnknown().eventType())
                                .with(shape.callbacks().onInvalidReplyUnknown().dataAdapter())
                                .on(shape.processType())
                                .identifiedBy(entityIdFromSession())
                                .output(d -> d.t1().t1()).masked(shape.masking().reply()) :
                            onEvent(shape.eventTypes().invalidReplyAndUnknown()).to(Unknown)
                                .assembleInput()
                                .output(d -> d.t1()).masked(shape.masking().reply())
                    ),
                d -> tuple(d.t1(), d.t2().invalidReason())
            )
    );
    return outcomes;
  }

  /// The transitions of a request which isn't stored: it is dispatched, sent and has its outcome in the session. It
  /// has no index, which would point to an entity which doesn't exist, and no delayed `TimeoutExpired`, which would
  /// fire in a session of its own: the send gives `TimeoutExpired` itself when the inflight timeout passes.
  private <T1, T2, T3, T4, T5, T6, T7, W, V> Map<State, List<TransitionModel<?, ?>>> notStoredTransitions(
      Shape<T1, T2, T3, T4, T5, T6, T7, M, W, V> shape
  ) {
    return Map.of(
        Begin, List.of(
            onEvent(shape.eventTypes().requestDispatched()).to(InFlight)
                .assemble(c -> tuple(c.input(), c.triggerEvent())) // the message, and the process
                .trigger(shape.send()).with(d -> shape.send().message(d.t1()))
                .output(d -> tuple(d.t1(), d.t2().entityId()))
        ),
        InFlight, outcomeTransitions(shape),
        Intermediate, List.of(),
        Failed, List.of(),
        Accepted, List.of(),
        Unknown, List.of()
    );
  }

  private <RI, RRI, T1, T2, T3, T4, T5, T6, T7, W, V> Map<State, List<TransitionModel<?, ?>>> transitions(
      Shape<T1, T2, T3, T4, T5, T6, T7, M, W, V> shape,
      Function<AtLeastOnce<RM>, EventType<RRI, ?>> rollbackRequestDispatched,
      BiFunction<DispatchContext, Tuple2<RI, M>, Mono<RRI>> rollbackMessageCreator
  ) {
    var inFlight = new ArrayList<TransitionModel<?, ?>>();
    if (rollbackOnUnknownOutbox != null)
      inFlight.add(
          onEvent(this.<RI>rollbackDispatched()).to(RolledBack)
              .assemble(c -> tuple(rollbackContext(c), tuple(c.input(), shape.dispatched(c.log()).t1())))
              .trigger(rollbackRequestDispatched.apply(rollbackOnUnknownOutbox))
              .withReactive(d -> rollbackMessageCreator.apply(d.t1(), d.t2()))
              .on(rollbackOnUnknownOutbox)
              .identifiedBy(newEntityId())
              .output()
      );
    inFlight.addAll(outcomeTransitions(shape));
    return Map.of(
        Begin, List.of(
            onEvent(shape.eventTypes().requestDispatched()).to(InFlight)
                .assemble(c -> tuple(
                    c.input(),
                    c.triggerEvent(), // process id
                    c.entityId() // my id
                ))

                .trigger(ProcessReferenced)
                .with(d -> d.t2().entityId()) // process id
                .on(Index)
                .identifiedBy(d -> newEntityId(d.t3()))

                .trigger(shape.send()).with(d -> shape.send().message(d.t1().t1()))
                .trigger(TimeoutExpired).after(_ -> shape.send().inflightTimeout())
                .output(d -> tuple(d.t1().t1(), d.t1().t2().entityId()))
                .masked(d -> tuple(shape.masking().message().apply(d.t1()), d.t2())),
            onEvent(shape.eventTypes().batchedRequestDispatched()).to(InFlight)
                .assemble(c -> tuple(
                    c.input().request(),
                    c.triggerEvent(), // process id
                    c.entityId(), // my id
                    c.input().batchId()
                ))

                .trigger(ProcessReferenced)
                .with(d -> d.t2().entityId()) // process id
                .on(Index)
                .identifiedBy(d -> newEntityId(d.t3()))

                .trigger(BatchReferenced)
                .with(d -> d.t1().t4()) // batch id
                .on(Index)
                .identifiedBy(d -> entityId(d.t1().t3())) // NB: entity id created above

                .trigger(shape.send()).with(d -> shape.send().message(d.t1().t1().t1()))
                .trigger(TimeoutExpired).after(_ -> shape.send().inflightTimeout())
                .output(d -> tuple(d.t1().t1().t1(), d.t1().t1().t2().entityId()))
                .masked(d -> tuple(shape.masking().message().apply(d.t1()), d.t2()))
        ),
        InFlight, inFlight,
        Intermediate, List.of(),
        Failed, List.of(),
        Accepted, rollbackOnAcceptedOutbox != null ? List.of(
                onEvent(this.<RI>rollbackDispatched()).to(RolledBack)
                    .assemble(c -> tuple(rollbackContext(c), tuple(c.input(), shape.dispatched(c.log()).t1())))
                    .trigger(rollbackRequestDispatched.apply(rollbackOnAcceptedOutbox))
                    .withReactive(d -> rollbackMessageCreator.apply(d.t1(), d.t2()))
                    .on(rollbackOnAcceptedOutbox)
                    .identifiedBy(newEntityId())
                    .output()
            ) : List.of(),
        Unknown, rollbackOnUnknownOutbox != null ? List.of(
            onEvent(this.<RI>rollbackDispatched()).to(RolledBack)
                .assemble(c -> tuple(rollbackContext(c), tuple(c.input(), shape.dispatched(c.log()).t1())))
                .trigger(rollbackRequestDispatched.apply(rollbackOnUnknownOutbox))
                .withReactive(d -> rollbackMessageCreator.apply(d.t1(), d.t2()))
                .on(rollbackOnUnknownOutbox)
                .identifiedBy(newEntityId())
                .output()
        ) : List.of(),
        RolledBack, List.of()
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

  /// The context which the rollback request is dispatched in: the process which rolls this request back.
  private static DispatchContext rollbackContext(TransitionContext<?> c) {
    return new DispatchContext(
        c.triggerEvent().entityId(),
        c.correlationId(),
        c.timestamp(),
        c.triggerEvent().eventNumber()
    );
  }

  /// The transitions of this outbox request. Unless it is the copy of [#withRollback(BiFunction)] or
  /// [#withBatchedRollback(BiFunction)], they have no rollback message creator, so a rollback of the request fails.
  @Override
  public Map<State, List<TransitionModel<?, ?>>> transitions() {
    var kept = transitions;
    // Asked for by a creator of a rollback outbox, before the rollback outboxes are there to trigger on
    return kept != null ? kept.get() : createTransitions();
  }

  private Map<State, List<TransitionModel<?, ?>>> createTransitions() {
    return transitionsCreator.apply(this);
  }

  /// A copy of this outbox request, with the same name and id, whose transitions roll the request back with the
  /// rollback message created by the given rollback message creator, from the data the rollback is dispatched with (of
  /// type `RI`) and the message being rolled back, and the context of the process rolling the request back. Requests
  /// are triggered on the copy instead of this, so it is the one the state machine runs. The copy is made once for each
  /// rollback message creator, so dispatchers with the same creator share it, while copies with different creators are
  /// different entity types with the same id, of which a state machine runs one.
  public <RI> AtMostOnce<M, RM> withRollback(
      BiFunction<DispatchContext, Tuple2<RI, M>, Mono<RM>> rollbackMessageCreator
  ) {
    return copy(false, rollbackMessageCreator, outbox -> outbox.transitions(outbox.shape, AtLeastOnce::requestDispatched, rollbackMessageCreator));
  }

  /// As [#withRollback(BiFunction)], with the rollback requests dispatched as part of a batch.
  public <RI> AtMostOnce<M, RM> withBatchedRollback(
      BiFunction<DispatchContext, Tuple2<RI, M>, Mono<BatchedRequest<RM>>> rollbackMessageCreator
  ) {
    return copy(true, rollbackMessageCreator, outbox -> outbox.transitions(outbox.shape, AtLeastOnce::batchedRequestDispatched, rollbackMessageCreator));
  }

  /// The copy with the rollback message creator, made the first time it is asked for
  private AtMostOnce<M, RM> copy(
      boolean batched,
      Object rollbackMessageCreator,
      Function<AtMostOnce<M, RM>, Map<State, List<TransitionModel<?, ?>>>> transitionsCreator
  ) {
    if (this instanceof NotStored<?>)
      throw new IllegalArgumentException(name + " isn't stored, so it can't be rolled back");
    synchronized (copies) {
      return copies.computeIfAbsent(new CopyKey(batched, rollbackMessageCreator), _ -> new AtMostOnce<>(this, transitionsCreator));
    }
  }

  /// A rollback message creator, compared by identity, and whether the rollback requests are batched
  private record CopyKey(boolean batched, Object rollbackMessageCreator) {
    @Override public boolean equals(Object o) {
      return o instanceof CopyKey(boolean b, Object c) && b == batched && c == rollbackMessageCreator;
    }
    @Override public int hashCode() {
      return System.identityHashCode(rollbackMessageCreator) * 31 + Boolean.hashCode(batched);
    }
  }

  @Override
  public String toString() {
    return name;
  }

  /// An at-most-once request which isn't stored, built with `notStored()` of its builder, e.g.
  /// [AtMostOnceBuilder#notStored()]. It is an entity of the session only (see [EntityType.NotStored]): none of its
  /// events are stored, neither `Request dispatched` nor the event of its outcome, with the reply, but they are told
  /// the callbacks and the listener as those of a stored request are. It has no delayed `TimeoutExpired`: when the
  /// inflight timeout passes without a reply, the send gives `TimeoutExpired`, and the outcome is `Unknown`, in the
  /// session. It can't be rolled back, masked or batched, which need the request in the event log.
  ///
  /// The send is an action, which runs once the transaction dispatching the request is committed. If the process
  /// stops in between, no outcome comes, and nothing in the event log tells that the request was dispatched: a stored
  /// entity which dispatches it stays in its state, so one which must move on whatever happens to the request needs a
  /// way of its own to, e.g. a delayed trigger.
  public static final class NotStored<M> extends AtMostOnce<M, Void> implements EntityType.NotStored {

    NotStored(String name, UUID id, Shape<?, ?, ?, ?, ?, ?, ?, M, ?, ?> shape) {
      super(name, id, shape, null, null);
    }
  }

  public enum States implements State {
    InFlight,
    Failed,
    Accepted,
    Unknown,
    RolledBack
  }

}
