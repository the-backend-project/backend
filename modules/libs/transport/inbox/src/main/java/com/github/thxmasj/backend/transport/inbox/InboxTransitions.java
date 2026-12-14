package com.github.thxmasj.backend.transport.inbox;

import static com.github.thxmasj.backend.core.BuiltinEventTypes.EventsRolledBack;
import static com.github.thxmasj.backend.core.EntitySelector.CreationMode.CreateIfNotExists;
import static com.github.thxmasj.backend.core.EntitySelector.entityId;
import static com.github.thxmasj.backend.core.EntitySelector.entityIdFromSession;
import static com.github.thxmasj.backend.core.EntityType.Begin;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static com.github.thxmasj.backend.core.Tuples.tuple;
import static com.github.thxmasj.backend.transport.inbox.InboxIndex.Index;
import static com.github.thxmasj.backend.transport.inbox.InboxIndex.ProcessReferenced;
import static com.github.thxmasj.backend.transport.inbox.InboxMessageIds.AuthorizationIdClaimed;
import static com.github.thxmasj.backend.transport.inbox.InboxMessageIds.MessageIdClaimed;
import static com.github.thxmasj.backend.transport.inbox.InboxMessageIds.MessageIds;
import static com.github.thxmasj.backend.transport.inbox.InboxMessageIds.RollbackMessageIdClaimed;
import static com.github.thxmasj.backend.transport.inbox.InboxState.Completed;
import static com.github.thxmasj.backend.transport.inbox.InboxState.Dispatched;
import static com.github.thxmasj.backend.transport.inbox.InboxState.Rejected;
import static com.github.thxmasj.backend.transport.inbox.InboxState.RejectedRollbackFromCompleted;
import static com.github.thxmasj.backend.transport.inbox.InboxState.RejectedRollbackFromDispatched;
import static com.github.thxmasj.backend.transport.inbox.InboxState.RolledBack;
import static com.github.thxmasj.backend.transport.inbox.InboxState.RollingBack;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EventLog;
import com.github.thxmasj.backend.core.EventReference;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.EventType.Rollback.Data;
import com.github.thxmasj.backend.core.GuardedTransition;
import com.github.thxmasj.backend.core.Severity;
import com.github.thxmasj.backend.core.State;
import com.github.thxmasj.backend.core.StateMachine.ProcessResult;
import com.github.thxmasj.backend.core.TransitionModel;
import com.github.thxmasj.backend.core.TransitionModelBuilder;
import com.github.thxmasj.backend.core.TransitionModelBuilder.Choices;
import com.github.thxmasj.backend.core.Tuples.Tuple2;
import com.github.thxmasj.backend.core.Tuples.Tuple3;
import com.github.thxmasj.backend.core.internal.EntityTypes;
import com.github.thxmasj.backend.transport.inbox.Replies.Kind;
import java.nio.charset.StandardCharsets;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/// The transitions of an inbox request, whatever transport receives its requests. A request is validated, claims its
/// message id if it has one, and is dispatched to the process of its body on the application, which completes it by
/// triggering a reply event type on it. Each outcome gives the routing a reply, which the transport creates, and which
/// is stored masked. A repeated request gets the reply of the first, and a rollback rolls back what the request caused.
public final class InboxTransitions<M, R, F, T> {

  private final RequestDefinition<M, R, F, T> request;
  private final InboxTransport<M, R, F> transport;
  private final InboxEventTypes<M, R, F> eventTypes;
  private final Replies<R, F> replies;
  /// The event types the application replies to the request with, by their ids
  private final Map<UUID, ReplyEventType<?, R>> replyEventTypes;

  private InboxTransitions(RequestDefinition<M, R, F, T> request, InboxTransport<M, R, F> transport) {
    this.request = request;
    this.transport = transport;
    this.eventTypes = transport.eventTypes();
    this.replies = transport.replies();
    this.replyEventTypes = replyEventTypes();
  }

  /// The transitions of the inbox request, by state
  public static <M, R, F, T> Map<State, List<TransitionModel<?, ?>>> of(
      RequestDefinition<M, R, F, T> request,
      InboxTransport<M, R, F> transport
  ) {
    return new InboxTransitions<>(request, transport).transitions();
  }

  private Map<State, List<TransitionModel<?, ?>>> transitions() {
    boolean rollback = request.rollback() != null;
    var transitions = new HashMap<State, List<TransitionModel<?, ?>>>();
    transitions.put(Begin, rollback ?
        List.of(receivedTransition(), rollbackReceivedTransition()) :
        List.of(receivedTransition())
    );
    var dispatched = new ArrayList<TransitionModel<?, ?>>();
    request.customReplies().forEach(reply -> dispatched.add(customReply(reply)));
    dispatched.addAll(List.of(
        completed(eventTypes.requestCompleted(), Completed, Kind.Accepted),
        completed(eventTypes.invalidRequestCompleted(), Completed, Kind.Invalid),
        // The application failed to process the request
        onEvent(eventTypes.failedRequestCompleted()).to(Completed).severity(Severity.Error)
            .assemble(c -> tuple(replies.reply(Kind.Failed, c.input().t1(), c.input().t2(), c.correlationId(), c.timestamp()), c.input().t2()))
            .trigger(eventTypes.responseCreated()).with(Tuple2::t1).on(InboxRouting.Group).identifiedBy(entityIdFromSession())
            .output(Tuple2::t1).masked(replyWithReferenceMask())
    ));
    if (rollback)
      dispatched.add(rollbackOfRequest(rollbackTransition(RejectedRollbackFromDispatched), Dispatched));
    transitions.put(Dispatched, dispatched);
    transitions.put(Completed, rollback ? List.of(rollbackOfRequest(rollbackTransition(RejectedRollbackFromCompleted), Completed)) : List.of());
    transitions.put(Rejected, List.of(
        completed(eventTypes.requestCompleted(), Completed, Kind.Rejected),
        onEvent(eventTypes.rejectedRequestCompleted()).to(Completed)
            .assembleInput()
            .trigger(eventTypes.responseCreated()).with(d -> d).on(InboxRouting.Group).identifiedBy(entityIdFromSession())
            .output(Tuple2::t1).masked(request.maskReply()),
        repeatedTransition(Completed)
    ));
    if (rollback) {
      transitions.put(RollingBack, List.of(
          completed(eventTypes.rollbackRequestCompleted(), RolledBack, Kind.Accepted),
          repeatedTransition(RolledBack)
      ));
      transitions.put(RejectedRollbackFromCompleted, List.of(
          completed(eventTypes.rollbackRequestCompleted(), Completed, Kind.Rejected)
      ));
      transitions.put(RejectedRollbackFromDispatched, List.of(
          completed(eventTypes.rollbackRequestCompleted(), Dispatched, Kind.Rejected)
      ));
      transitions.put(RolledBack, List.of(rollbackOfRequest(repeatedRollbackTransition(), RolledBack)));
    }
    return Map.copyOf(transitions);
  }

  /// The application completes the request with a reply of the kind, which is given the routing
  private TransitionModel<?, ?> completed(
      ReplyEventType<Tuple2<String, EventReference>, R> eventType,
      State to,
      Kind kind
  ) {
    return onEvent(eventType).to(to)
        .assemble(c -> tuple(replies.reply(kind, c.input().t1(), c.input().t2(), c.correlationId(), c.timestamp()), c.input().t2()))
        .trigger(eventTypes.responseCreated()).with(Tuple2::t1).on(InboxRouting.Group).identifiedBy(entityIdFromSession())
        .output(Tuple2::t1).masked(replyWithReferenceMask());
  }

  /// A repeated request gets the reply of the first one
  private TransitionModel<?, ?> repeatedTransition(State to) {
    return onEvent(eventTypes.duplicatedRequestCompleted()).to(to)
        .assemble(c -> repeated(c.input(), c.correlationId(), c.timestamp()))
        .trigger(eventTypes.responseCreated()).with(d -> d).on(InboxRouting.Group).identifiedBy(entityIdFromSession())
        .output(Tuple2::t1).masked(request.maskReply());
  }

  /// A received request is validated, and dispatched to the application if it is valid. A request authorized by a
  /// credential which may be used once claims its id first, and is refused if it was claimed before. A request with a
  /// message id then claims it, so that a retry is recognised, while a request of an inbox request without a message id
  /// is not deduplicated, and is dispatched as it is.
  private TransitionModel<?, ?> receivedTransition() {
    var validated = rejected(
        onEvent(eventTypes.requestReceived()).to(Dispatched)
            .assemble(c -> Validator.validate(request.checks(), c.input()))
    );
    // Only an authorizer which says it may gives a one-time id
    if (Authorizer.authorizesOnce(request.checks().authorizer()))
      validated = validated.when(InboxTransitions::isAuthorizedOnce).then(oneTimeIdClaimTransition(), v -> v);
    if (request.deduplicated())
      return validated.otherwise(dispatchChoiceTransition(), Validation::dispatch);
    return request.processes().size() == 1 ?
        validated.otherwise(dispatchTransition(0), Validation::routedRequest) :
        validated.otherwise(contentChoiceTransition(), Validation::dispatch);
  }

  /// A message that isn't valid is rejected as invalid, and one the authorizer refuses as unauthorized. Without an
  /// authorizer a message can't be refused, so there is no transition for that. A rollback has an authorizer if and
  /// only if its request has one.
  private <I, B, O> Choices<I, Validation<M, B, F>, O> rejected(TransitionModelBuilder<I, Validation<M, B, F>, O> validated) {
    var rejected = validated.when(Validation::isInvalid).then(rejectedAsInvalid(), Validation::invalidReason);
    return request.checks().authorizer() == null ?
        rejected :
        rejected.when(Validation::isRefused).then(rejectedAsUnauthorized(), Validation::refusal);
  }

  /// Claims the one-time id of the credential the request is authorized by, and goes on with the request unless the id
  /// was claimed before, e.g. by a replay of the request
  private TransitionModel<Validation<M, T, F>, Void> oneTimeIdClaimTransition() {
    // An id of the request, as its message id is, which it claims next if it has one
    var claimed = onEvent(this.<Validation<M, T, F>>requestAuthorizedOnce()).to(Dispatched)
        .assemble(c -> tuple(c.input(), c.entityId()))
        .trigger(AuthorizationIdClaimed).with(d -> authorizedOnce(d.t1()).oneTimeId()).on(MessageIds).identifiedBy(d -> entityId(d.t2(), CreateIfNotExists))
        .when(d -> d.t2().isIdExists()).then(rejectedAsReplayed(Completed), d -> authorizedOnce(d.t1().t1()).reused());
    // On as a request without a one-time id
    if (request.deduplicated())
      return claimed.otherwise(dispatchChoiceTransition(), d -> d.t1().t1().dispatch());
    return request.processes().size() == 1 ?
        claimed.otherwise(dispatchTransition(0), d -> d.t1().t1().routedRequest()) :
        claimed.otherwise(contentChoiceTransition(), d -> d.t1().t1().dispatch());
  }

  private TransitionModel<String, R> rejectedAsInvalid() {
    return onEvent(eventTypes.requestRejectedAsInvalid()).to(Completed)
        .assemble(c -> replies.reply(Kind.Invalid, c.input(), null, c.correlationId(), c.timestamp()))
        .trigger(eventTypes.responseCreated()).with(d -> d).on(InboxRouting.Group).identifiedBy(entityIdFromSession())
        .output(Tuple2::t1).masked(request.maskReply());
  }

  private TransitionModel<F, R> rejectedAsUnauthorized() {
    return rejectedAsUnauthorized(Completed);
  }

  /// @param to the state of the entity after the refusal
  private TransitionModel<F, R> rejectedAsUnauthorized(State to) {
    return onEvent(eventTypes.requestRejectedAsUnauthorized()).to(to)
        .assemble(c -> replies.refused(c.input(), c.correlationId(), c.timestamp()))
        .trigger(eventTypes.responseCreated()).with(d -> d).on(InboxRouting.Group).identifiedBy(entityIdFromSession())
        .output(Tuple2::t1).masked(request.maskReply());
  }

  /// Whether the rollback's authorizer may authorize it by a credential which may be used once
  private boolean rollbackAuthorizedOnce() {
    return Authorizer.authorizesOnce(request.rollback().checks().authorizer());
  }

  /// The transition of a rollback received by the entity of the request it rolls back, which validates it once, and
  /// hands the validated rollback on. The routing routes a rollback here only if it found it valid and authorized,
  /// but its authorizer may refuse it now, e.g. as a DPoP proof has expired since: it is answered with the refusal,
  /// and the entity stays in its state. If the authorizer may authorize the rollback once, the rollback claims its
  /// one-time id first, as a request does, and is refused as replayed if it was claimed before.
  ///
  /// @param validated the transition of the validated rollback, on [InboxEventTypes#rollbackRequestValidated()]
  /// @param state     the state of the entity, which a refused rollback leaves it in
  private TransitionModel<?, ?> rollbackOfRequest(TransitionModel<RoutedRequest<M, ?>, ?> validated, State state) {
    var received = onEvent(eventTypes.rollbackRequestReceived()).to(RollingBack)
        .assemble(c -> rollbackValidation(c.input()));
    if (request.rollback().checks().authorizer() == null)
      return received.otherwise(validated, Validation::routedRequest);
    var checked = received.when(Validation::isRefused).then(rejectedAsUnauthorized(state), Validation::refusal);
    if (rollbackAuthorizedOnce())
      checked = checked.when(InboxTransitions::isAuthorizedOnce).then(rollbackClaim(validated, Validation::routedRequest, state), v -> v);
    return checked.otherwise(validated, Validation::routedRequest);
  }

  /// Claims the one-time id of the credential a rollback is authorized by, and goes on with the rollback unless the id
  /// was claimed before
  ///
  /// @param next      the transition of the rollback, of the validation
  /// @param nextInput the input of the next transition
  /// @param replayed  the state of the entity after a rollback refused as replayed
  private <N> TransitionModel<Validation<M, ?, F>, Void> rollbackClaim(TransitionModel<N, ?> next, Function<Validation<M, ?, F>, N> nextInput, State replayed) {
    return onEvent(this.<Validation<M, ?, F>>rollbackRequestAuthorizedOnce()).to(RollingBack)
        .assemble(c -> tuple(c.input(), c.entityId()))
        .trigger(AuthorizationIdClaimed).with(d -> authorizedOnce(d.t1()).oneTimeId()).on(MessageIds).identifiedBy(d -> entityId(d.t2(), CreateIfNotExists))
        .when(d -> d.t2().isIdExists()).then(rejectedAsReplayed(replayed), d -> authorizedOnce(d.t1().t1()).reused())
        .otherwise(next, d -> nextInput.apply(d.t1().t1()));
  }

  private Validation<M, ?, F> rollbackValidation(M rollback) {
    return Validator.validateRollback(request.rollback().checks(), rollback);
  }

  /// Whether a valid message is authorized by a credential which may be used once, whose id is to be claimed
  private static boolean isAuthorizedOnce(Validation<?, ?, ?> validation) {
    return validation.authorization() != null && validation.authorization().isOnce();
  }

  /// The authorization of a message authorized by a credential which may be used once, with its one-time id
  private static <F> Authorization.Authorized<F> authorizedOnce(Validation<?, ?, F> validation) {
    return (Authorization.Authorized<F>) validation.authorization();
  }

  /// A request whose one-time id was claimed before is a warning for monitoring, as a client doesn't use a credential
  /// twice, and is answered with the refusal its authorizer gave
  ///
  /// @param to the state of the entity after the refusal
  private TransitionModel<F, R> rejectedAsReplayed(State to) {
    return onEvent(eventTypes.requestRejectedAsReplayed()).to(to).severity(Severity.Warning)
        .assemble(c -> replies.refused(c.input(), c.correlationId(), c.timestamp()))
        .trigger(eventTypes.responseCreated()).with(d -> d).on(InboxRouting.Group).identifiedBy(entityIdFromSession())
        .output(Tuple2::t1).masked(request.maskReply());
  }

  @SuppressWarnings({"unchecked", "rawtypes"})
  private <D> EventType<D, Void> requestAuthorizedOnce() {
    return (EventType) eventTypes.requestAuthorizedOnce();
  }

  @SuppressWarnings({"unchecked", "rawtypes"})
  private <D> EventType<D, Void> rollbackRequestAuthorizedOnce() {
    return (EventType) eventTypes.rollbackRequestAuthorizedOnce();
  }

  @SuppressWarnings({"unchecked", "rawtypes"})
  private <D> EventType<D, Void> requestDispatched() {
    return (EventType) eventTypes.requestDispatched();
  }

  @SuppressWarnings({"unchecked", "rawtypes"})
  private <D> EventType<D, Void> requestValidated() {
    return (EventType) eventTypes.requestValidated();
  }

  /// Whether the request is a repeat of the request of the entity which has its message id, accepted or rejected by
  /// the application, so that it gets the same reply. An entity of another inbox request has another request, and one
  /// whose request is still being dispatched has no reply yet, so the request is no repeat of them.
  private boolean isSameRequest(M newRequest, EventLog existing) {
    if (!existing.entityType().equals(request.entityType()) || !hasReply(existing))
      return false;
    return existing.oneIfExists(eventTypes.requestAccepted()).map(Tuple2::t1)
        .or(() -> existing.oneIfExists(eventTypes.requestRejected()))
        // The first request is stored masked, so the two are compared masked
        .map(original -> request.normalizer().apply(request.maskMessage().apply(newRequest))
            .equals(request.normalizer().apply(request.maskMessage().apply(original))))
        .orElse(false);
  }

  /// The event types the application replies to the request with: those of every inbox request, and those of its own
  private Map<UUID, ReplyEventType<?, R>> replyEventTypes() {
    var replyEventTypes = new HashMap<UUID, ReplyEventType<?, R>>();
    for (var replyEventType : List.<ReplyEventType<?, R>>of(
        eventTypes.requestCompleted(),
        eventTypes.rollbackRequestCompleted(),
        eventTypes.invalidRequestCompleted(),
        eventTypes.failedRequestCompleted()
    ))
      replyEventTypes.put(replyEventType.id(), replyEventType);
    request.customReplies().forEach(reply -> replyEventTypes.put(reply.eventType().id(), reply.eventType()));
    return Map.copyOf(replyEventTypes);
  }

  /// The first reply of the application to the request, and the event it refers to, found by the event type of the
  /// reply rather than by its data type, which may be that of other events, e.g. when the messages and replies are of
  /// the same type
  private Optional<Tuple2<R, EventReference>> firstReply(EventLog log) {
    for (var event : log.effectiveEvents()) {
      ReplyEventType<?, R> replyEventType = replyEventTypes.get(event.type().id());
      // The first event of the type, which is this one, found by its id, as the event may have another instance of it
      if (replyEventType != null)
        return Optional.of(log.one(replyEventType));
    }
    return Optional.empty();
  }

  private boolean hasReply(EventLog log) {
    return firstReply(log).isPresent();
  }

  /// Dispatches the request to the process chosen by its content, of several processes
  private TransitionModel<Dispatch<M, T>, Void> contentChoiceTransition() {
    int last = request.processes().size() - 1;
    var choices = new ArrayList<GuardedTransition<Dispatch<M, T>, RoutedRequest<M, T>, ?>>();
    for (int i = 0; i < last; i++) {
      int process = i;
      choices.add(new GuardedTransition<>(d -> d.process() == process, dispatchTransition(process), Dispatch::routedRequest));
    }
    return onEvent(this.<Dispatch<M, T>>requestDispatched()).to(Dispatched)
        .assembleInput()
        .choice(choices)
        .otherwise(dispatchTransition(last), Dispatch::routedRequest);
  }

  /// The event of the dispatch to the process, named after its content predicate if it has one. It is never stored,
  /// as one of the outcomes of the dispatch always is.
  private EventType<RoutedRequest<M, T>, Void> dispatchedTo(int process) {
    var description = request.processes().get(process).description();
    if (description == null)
      return requestDispatched();
    return EventType.of(
        "Request dispatched [" + description + "]",
        UUID.nameUUIDFromBytes((request.entityType().id() + "/" + process).getBytes(StandardCharsets.UTF_8)),
        DataType.unknown(),
        DataType.none()
    );
  }

  /// Claims the message id of the request, and dispatches it unless the id is taken by an earlier request
  private TransitionModel<Dispatch<M, T>, Void> dispatchChoiceTransition() {
    var claimed = onEvent(this.<Dispatch<M, T>>requestValidated()).to(Dispatched)
        .assemble(c -> tuple(c.input(), c.entityId()))
        .trigger(MessageIdClaimed).with(d -> d.t1().routedRequest().messageId()).on(MessageIds).identifiedBy(d -> entityId(d.t2(), CreateIfNotExists))
        .when(d -> d.t2().isIdExists() && d.t2().idExists().log().oneIfExists(eventTypes.rollbackRequestAccepted()).isPresent()).then(
            onEvent(eventTypes.requestRejected()).to(Rejected)
                .assemble(c -> tuple(
                    c.input().t1(), // reason
                    c.input().t2(), // original entity id
                    c.input().t3(), // request
                    c.correlationId(),
                    c.timestamp()
                ))
                .trigger(eventTypes.rejectedRequestCompleted()).with(d -> replies.reply(Kind.Rejected, d.t1(), null, d.t4(), d.t5())).on(request.entityType()).identifiedBy(entityIdFromSession())
                .output(d -> d.t1().t3()).masked(request.maskMessage()),
            d -> tuple("Rolled back", d.t2().idExists().log().entityId(), d.t1().t1().routedRequest().message())
        )
        .when(d -> d.t2().isIdExists() && isSameRequest(d.t1().t1().routedRequest().message(), d.t2().idExists().log())).then(
            onEvent(eventTypes.duplicateRequestRejected()).to(Rejected)
                .assembleInput()
                .trigger(eventTypes.duplicatedRequestCompleted()).with(Tuple2::t2).on(request.entityType()).identifiedBy(entityIdFromSession())
                .output(d -> d.t1().t1()).masked(request.maskMessage()),
            d -> tuple(
                d.t1().t1().routedRequest().message(),
                firstReply(d.t2().idExists().log()).orElseThrow().t1()
            )
        )
        .when(d -> d.t2().isIdExists()).then(
            onEvent(eventTypes.requestRejected()).to(Rejected)
                .assemble(c -> tuple(
                    c.input().t1(), // reason
                    c.input().t2(), // original entity id
                    c.input().t3(), // request
                    c.correlationId(),
                    c.timestamp()
                ))
                .trigger(eventTypes.rejectedRequestCompleted()).with(d -> replies.reply(Kind.Invalid, d.t1(), null, d.t4(), d.t5())).on(request.entityType()).identifiedBy(entityIdFromSession())
                .output(d -> d.t1().t3()).masked(request.maskMessage()),
            d -> tuple("Conflict", d.t2().idExists().log().entityId(), d.t1().t1().routedRequest().message())
        );
    return request.processes().size() == 1 ?
        claimed.otherwise(dispatchTransition(0), d -> d.t1().t1().routedRequest()) :
        claimed.otherwise(contentChoiceTransition(), d -> d.t1().t1());
  }

  /// Triggers the event of the process of the request on the application
  private <U> TransitionModel<RoutedRequest<M, T>, Void> dispatchTransition(int processIndex) {
    @SuppressWarnings("unchecked")
    InboxProcess<M, T, U> process = (InboxProcess<M, T, U>) request.processes().get(processIndex);
    return onEvent(dispatchedTo(processIndex)).to(Dispatched)
        .assembleInput()
        .trigger(process.eventType()).with(process.input()).on(process.entityType()).identifiedBy(RoutedRequest::processSelector)
        .when(d -> d.t2().isRejected()).then(
            onEvent(eventTypes.requestRejected()).to(Rejected)
                .assembleInput()
                .trigger(eventTypes.requestCompleted())
                .with(d -> tuple(d.t1(), new EventReference(d.t2(), 0))) // TODO
                .on(request.entityType())
                .identifiedBy(entityIdFromSession())
                .output(d -> d.t1().t3()).masked(request.maskMessage()),
            d -> tuple(d.t2().rejected().exception().getMessage(), d.t2().rejected().exception().entityId(), d.t1().message())
        )
        .when(d -> d.t2().isUnknownId()).then(
            onEvent(eventTypes.requestRejected()).to(Rejected)
                .assemble(c -> c)
                .trigger(eventTypes.rejectedRequestCompleted()).with(d -> replies.reply(Kind.Invalid, "No such entity", null, d.correlationId(), d.timestamp())).on(request.entityType()).identifiedBy(entityIdFromSession())
                .output(d -> d.t1().input().t3()).masked(request.maskMessage()),
            d -> tuple(d.t2().unknownId().exception().getMessage(), null, d.t1().message())
        )
        .when(_ -> process.eventType() instanceof EventType.Rollback).then(
            EntityTypes.stored(request.entityType()) ?
                onEvent(eventTypes.requestAccepted()).to(Dispatched)
                    .assemble(c -> tuple(c.input().t1(), c.input().t2(), c.entityId()))
                    .trigger(ProcessReferenced).with(d -> d.t2().entityId()).on(Index).identifiedBy(d -> entityId(d.t3(), CreateIfNotExists))
                    .trigger(eventTypes.requestCompleted()).with(d -> tuple("Cancelled", d.t1().t2())).on(request.entityType()).identifiedBy(entityIdFromSession())
                    .output(d -> tuple(d.t1().t1().t1().message(), d.t1().t1().t2())).masked(messageWithReferenceMask()) :
                onEvent(eventTypes.requestAccepted()).to(Dispatched)
                    .assembleInput()
                    .trigger(eventTypes.requestCompleted()).with(d -> tuple("Cancelled", d.t2())).on(request.entityType()).identifiedBy(entityIdFromSession())
                    .output(d -> tuple(d.t1().t1().message(), d.t1().t2())),
            d -> tuple(d.t1(), new EventReference(d.t2().accepted().event().entityId(), d.t2().accepted().event().eventNumber()))
        )
        .when(d -> d.t2().isAccepted()).then(
            accepted(),
            d -> tuple(d.t1(), new EventReference(d.t2().accepted().event().entityId(), d.t2().accepted().event().eventNumber()))
        )
        .when(d -> d.t2().isCompleted()).then(
            accepted(),
            d -> tuple(d.t1(), new EventReference(d.t2().completed().entityId(), d.t2().completed().eventNumber()))
        )
        .when(d -> d.t2() instanceof ProcessResult.Pending<?, ?, ?> p && InboxRouting.Group.includes(p.exception().entityType())).then(
            // TODO: Can immediate reply in router be handled like this?
            onEvent(eventTypes.requestAccepted()).to(Dispatched)
                .assemble((input, log) -> tuple(input.t1(), input.t2(), log.entityId()))
                .output(d -> tuple(d.t1().message(), d.t2())).masked(messageWithReferenceMask()),
            d -> tuple(d.t1(), new EventReference(d.t2().pending().exception().entityId(), 0 /* eventNumber not used in transition anyways */))
        )
        .otherwise(
            // TODO: How to handle unknown process result? ("should never happen")
            accepted(),
            d -> tuple(d.t1(), new EventReference(d.t2().accepted().event().entityId(), d.t2().accepted().event().eventNumber()))
        );
  }

  /// The request is accepted by the application, and indexed by the entity of the application, by which the requests of
  /// an entity are found. A request which is not stored is not indexed, as it can't be found.
  private TransitionModel<Tuple2<RoutedRequest<M, ?>, EventReference>, Tuple2<M, EventReference>> accepted() {
    if (!EntityTypes.stored(request.entityType()))
      return onEvent(eventTypes.requestAccepted()).to(Dispatched)
          .assembleInput()
          .output(d -> tuple(d.t1().message(), d.t2()));
    return onEvent(eventTypes.requestAccepted()).to(Dispatched)
        .assemble(c -> tuple(c.input().t1(), c.input().t2(), c.entityId()))
        .trigger(ProcessReferenced).with(d -> d.t2().entityId()).on(Index).identifiedBy(d -> entityId(d.t3(), CreateIfNotExists))
        .output(d -> tuple(d.t1().t1().message(), d.t1().t2())).masked(messageWithReferenceMask());
  }

  /// A rollback of a request not received: the message id is claimed so that a later request with it is rejected
  private TransitionModel<M, ?> rollbackReceivedTransition() {
    var validated = rejected(
        onEvent(eventTypes.rollbackRequestReceived()).to(RollingBack)
            .assemble(c -> rollbackValidation(c.input()))
    );
    var accepted = nothingToRollBack();
    if (rollbackAuthorizedOnce())
      validated = validated.when(InboxTransitions::isAuthorizedOnce).then(rollbackClaim(accepted, v -> tuple("Nothing to roll back", v.routedRequest(), null), Completed), v -> v);
    return validated.otherwise(accepted, v -> tuple("Nothing to roll back", v.routedRequest(), null)); // TODO: EventReference is null
  }

  /// A rollback of a request not received is accepted, with nothing to roll back
  private TransitionModel<Tuple3<String, RoutedRequest<M, ?>, EventReference>, M> nothingToRollBack() {
    return onEvent(eventTypes.rollbackRequestAccepted()).to(RollingBack)
            .assemble(c -> tuple(c.input(), c.entityId()))
            .trigger(MessageIdClaimed).with(d -> d.t1().t2().messageId()).on(MessageIds).identifiedBy(d -> entityId(d.t2(), CreateIfNotExists))
            .trigger(eventTypes.rollbackRequestCompleted())
            .with(d -> tuple(d.t1().t1().t1(), d.t1().t1().t3()))
            .on(request.entityType())
            .identifiedBy(entityIdFromSession())
            .output(d -> d.t1().t1().t1().t2().message()).masked(request.maskMessage());
  }

  /// A rollback of a dispatched or completed request rolls back the events the request caused on the application
  private TransitionModel<RoutedRequest<M, ?>, ?> rollbackTransition(State rejectedState) {
    return onEvent(eventTypes.rollbackRequestValidated()).to(RollingBack)
        .assemble((input, log) -> tuple(input, log.entityId(), log.one(eventTypes.requestAccepted()).t2()))
        .trigger(EventsRolledBack).with(d -> new Data(d.t3().eventNumber() - 1, transport.rollbackReason())).on(request.processes().getFirst().entityType()).identifiedBy(d -> entityId(d.t3().entityId()))
        .when(d -> d.t2().isRejected()).then(
            onEvent(eventTypes.requestRejected()).to(rejectedState)
                .assembleInput()
                .trigger(eventTypes.rollbackRequestCompleted()).with(d -> tuple(d.t1(), new EventReference(d.t2(), 0))).on(request.entityType()).identifiedBy(entityIdFromSession())
                .output(d -> d.t1().t3()).masked(request.maskMessage()),
            d -> tuple(d.t2().rejected().exception().getMessage(), d.t2().rejected().exception().entityId(), d.t1().t1().message())
        )
        .when(d -> d.t2().isAccepted()).then(
            onEvent(eventTypes.rollbackRequestAccepted()).to(RollingBack)
                .assemble(c -> tuple(c.input(), c.entityId()))
                .trigger(RollbackMessageIdClaimed).with(d -> d.t1().t2().messageId()).on(MessageIds).identifiedBy(d -> entityId(d.t2(), CreateIfNotExists))
                .trigger(eventTypes.rollbackRequestCompleted()).with(d -> tuple(d.t1().t1().t1(), d.t1().t1().t3())).on(request.entityType()).identifiedBy(entityIdFromSession())
                .output(d -> d.t1().t1().t1().t2().message()).masked(request.maskMessage()),
            d -> tuple(
                "Rolled back",
                d.t1().t1(),
                new EventReference(d.t2().accepted().event().entityId(), d.t2().accepted().event().eventNumber())
            )
        )
        // The rollback on the application is pending, or its entity isn't known: the rollback request is stored
        .otherwise(onEvent(eventTypes.rollbackRequestReceived()).to(RollingBack).output(), d -> d.t1().t1().message());
  }

  /// Whether the rollback is equal to the first one with the same message id after normalizing, as for requests
  private boolean isSameRollback(M rollback, M first) {
    var normalizer = request.rollback().normalizer();
    // The first rollback is stored masked, so the two are compared masked
    return normalizer.apply(request.maskMessage().apply(rollback)).equals(normalizer.apply(request.maskMessage().apply(first)));
  }

  /// A rollback repeated after the request is rolled back, or found to have nothing to roll back, gets the reply of the
  /// first one
  private TransitionModel<RoutedRequest<M, ?>, ?> repeatedRollbackTransition() {
    return onEvent(eventTypes.rollbackRequestValidated()).to(RollingBack)
        .assemble(c -> tuple(
            c.input(),
            c.log().one(eventTypes.rollbackRequestAccepted()),
            c.log().one(eventTypes.rollbackRequestCompleted()),
            c.log().entityId()
        ))
        // A retry of the first rollback is equal to it after normalizing
        .when(d -> isSameRollback(d.t1().message(), d.t2())).then(
            onEvent(eventTypes.duplicateRequestRejected()).to(RollingBack)
                .assembleInput()
                .trigger(eventTypes.duplicatedRequestCompleted()).with(Tuple2::t2).on(request.entityType()).identifiedBy(entityIdFromSession())
                .output(d -> d.t1().t1()).masked(request.maskMessage()),
            d -> tuple(d.t1().message(), d.t3().t1())
        )
        .otherwise(
            onEvent(eventTypes.requestRejected()).to(Rejected)
                .assemble(c -> tuple(
                    c.input().t1(), // reason
                    c.input().t2(), // original entity id
                    c.input().t3(), // request
                    c.correlationId(),
                    c.timestamp()
                ))
                .trigger(eventTypes.rejectedRequestCompleted()).with(d -> replies.reply(Kind.Invalid, d.t1(), null, d.t4(), d.t5())).on(request.entityType()).identifiedBy(entityIdFromSession())
                .output(d -> d.t1().t3()).masked(request.maskMessage()),
            d -> tuple("Conflict", d.t4(), d.t1().message())
        );
  }

  private <I> TransitionModel<?, ?> customReply(CustomReply<I, R> reply) {
    return onEvent(reply.eventType()).to(Completed)
        .assemble(c -> tuple(reply.replyCreator().apply(c), c.eventReference()))
        .trigger(eventTypes.responseCreated()).with(Tuple2::t1).on(InboxRouting.Group).identifiedBy(entityIdFromSession())
        .output(Tuple2::t1).masked(replyWithReferenceMask());
  }

  /// The mask of the reply of a [ReplyEventType] with its reference, as stored
  private UnaryOperator<Tuple2<R, EventReference>> replyWithReferenceMask() {
    return firstMasked(request.maskReply());
  }

  /// The mask of the request of [InboxEventTypes#requestAccepted()] with its reference, as stored
  private UnaryOperator<Tuple2<M, EventReference>> messageWithReferenceMask() {
    return firstMasked(request.maskMessage());
  }

  /// The mask of a message with its reference, which masks the message
  private static <X> UnaryOperator<Tuple2<X, EventReference>> firstMasked(UnaryOperator<X> mask) {
    return d -> tuple(mask.apply(d.t1()), d.t2());
  }

  /// The reply of a retried request or rollback: the reply of the first one as stored, unless something of it is
  /// masked, which the retry can't be given. It is then refused, rather than given a reply with `***` for e.g. a
  /// cookie, which the client would take as the value.
  private R repeated(R stored, String correlationId, ZonedDateTime timestamp) {
    if (!request.replyMasked().test(stored))
      return stored;
    return replies.reply(Kind.Unrepeatable, null, null, correlationId, timestamp);
  }
}
