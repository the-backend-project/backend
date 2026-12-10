package com.github.thxmasj.backend.http.outbox;

import static com.github.thxmasj.backend.core.EntitySelector.entityId;
import static com.github.thxmasj.backend.core.EntitySelector.entityIdFromSession;
import static com.github.thxmasj.backend.core.EntitySelector.newEntityId;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static com.github.thxmasj.backend.core.Tuples.tuple;
import static com.github.thxmasj.backend.http.outbox.AtMostOnce.States.Accepted;
import static com.github.thxmasj.backend.http.outbox.AtMostOnce.States.Failed;
import static com.github.thxmasj.backend.http.outbox.AtMostOnce.States.InFlight;
import static com.github.thxmasj.backend.http.outbox.AtMostOnce.States.Intermediate;
import static com.github.thxmasj.backend.http.outbox.AtMostOnce.States.RolledBack;
import static com.github.thxmasj.backend.http.outbox.AtMostOnce.States.Unknown;
import static com.github.thxmasj.backend.http.outbox.EventTypes.ConnectionDropped;
import static com.github.thxmasj.backend.http.outbox.EventTypes.AccessTokenUnavailable;
import static com.github.thxmasj.backend.http.outbox.EventTypes.ConnectionFailed;
import static com.github.thxmasj.backend.http.outbox.EventTypes.ExchangeFailed;
import static com.github.thxmasj.backend.http.outbox.EventTypes.NotSentInTime;
import static com.github.thxmasj.backend.http.outbox.EventTypes.NotStarted;
import static com.github.thxmasj.backend.http.outbox.EventTypes.ResponseReceived;
import static com.github.thxmasj.backend.http.outbox.EventTypes.TimeoutExpired;
import static com.github.thxmasj.backend.http.outbox.HttpOutboxRequest.toHttpRequest;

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
import com.github.thxmasj.backend.http.HttpClient;
import com.github.thxmasj.backend.http.HttpDataType;
import com.github.thxmasj.backend.core.internal.Memoized;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpResponse;
import com.github.thxmasj.backend.http.Masking;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;
import reactor.core.publisher.Mono;

/// An outbox request which is dispatched at most once, with request payloads of type `RQ`. It can be rolled back by
/// rollback outboxes with request payloads of type `RRQ`. The rollback request message is created by a rollback message
/// creator, from the data the rollback is dispatched with and the request being rolled back. Like the creator of the
/// request message, it is kept outside the outbox request; it is given to [#withRollback(BiFunction)] or
/// [#withBatchedRollback(BiFunction)], e.g. by a [Dispatcher], which give a copy of the outbox request with the
/// transitions rolling back with it.
public final class AtMostOnce<RQ, RRQ> implements HttpOutboxRequest<RQ> {

  private final String name;
  private final UUID id;
  private final AtLeastOnce<RRQ> rollbackOnAcceptedOutbox;
  private final AtLeastOnce<RRQ> rollbackOnUnknownOutbox;
  private final Shape<?, ?, ?, ?, ?, ?, ?, RQ, ?> shape;
  /// The creators of the rollback outboxes, given this, which a copy creates its own rollback outboxes with
  private final Function<AtMostOnce<RQ, RRQ>, AtLeastOnce<RRQ>> rollbackOnAcceptedOutboxSupplier;
  private final Function<AtMostOnce<RQ, RRQ>, AtLeastOnce<RRQ>> rollbackOnUnknownOutboxSupplier;
  private final Function<AtMostOnce<RQ, RRQ>, Map<State, List<TransitionModel<?, ?>>>> transitionsCreator;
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
  private final Map<CopyKey, AtMostOnce<RQ, RRQ>> copies = new HashMap<>();

  /// The callbacks of the outcomes of a request, events triggered on the entity of the process which dispatched it
  record Callbacks<T1, T2, T3, T4, T5, T6, T7, RS>(
      Callback<EntityType, T1> onNotSent,
      Callback<EntityType, T2> onMissingResponse,
      Callback<HttpResponse<RS>, T3> onSuccess,
      Callback<HttpResponse<RS>, T4> onFailure,
      Callback<HttpResponse<RS>, T7> onValidResponseUnknown,
      Callback<Tuple2<HttpResponse<byte[]>, String>, T5> onInvalidResponseRejection,
      Callback<Tuple2<HttpResponse<byte[]>, String>, T6> onInvalidResponseUnknown
  ) {}

  /// How a response is parsed, by a content parser or one aware of the request, and what its outcome is
  record ResponseRules<RQ, RS>(
      Function<HttpResponse<byte[]>, Validated<RS>> contentParser,
      BiFunction<HttpRequest<RQ>, HttpResponse<byte[]>, Validated<RS>> requestAwareContentParser,
      Predicate<HttpResponse<RS>> isAccepted,
      Predicate<HttpResponse<RS>> isRejected,
      Predicate<Tuple2<HttpResponse<byte[]>, String>> isRejectedByInvalidResponse
  ) {}

  /// What an at-most-once request is: its payloads, how it is sent, the process it is of, its callbacks, how its
  /// responses are handled and what is masked of it in the event log
  record Shape<T1, T2, T3, T4, T5, T6, T7, RQ, RS>(
      DataType<RQ> requestPayloadType,
      DataType<RS> responsePayloadType,
      ForwardAction forward,
      Duration inflightTimeout,
      EntityType processType,
      Callbacks<T1, T2, T3, T4, T5, T6, T7, RS> callbacks,
      ResponseRules<RQ, RS> rules,
      Masking masking,
      ShapeEventTypes<RQ, RS> eventTypes
  ) {

    /// The request as stored, masked as bytes. A body which can't be read as the payload once masked is stored as none.
    HttpRequest<RQ> maskedRequest(HttpRequest<RQ> request) {
      if (!masking.appliesTo(request))
        return request;
      HttpRequest<byte[]> raw = request.map(body -> body != null ? requestPayloadType.marshal(body) : null);
      return masking.mask(raw).map(body -> payload(requestPayloadType, body));
    }

    /// The response as stored, masked as bytes. A body which can't be read as the payload once masked, e.g. a masked
    /// JSON body, is stored as none.
    HttpResponse<RS> maskedResponse(HttpResponse<RS> response) {
      if (!masking.appliesTo(response))
        return response;
      HttpResponse<byte[]> raw = response.map(body -> body != null ? responsePayloadType.marshal(body) : null);
      return masking.mask(raw).map(body -> payload(responsePayloadType, body));
    }

    private static <P> P payload(DataType<P> payloadType, byte[] body) {
      if (body == null)
        return null;
      try {
        return payloadType.unmarshal(body);
      } catch (RuntimeException e) {
        return null;
      }
    }

    /// The request message and the process id of the dispatched request, whether batched or not.
    Tuple2<HttpRequest<RQ>, UUID> dispatched(EventLog log) {
      return log.one(eventTypes.requestDispatched(), eventTypes.batchedRequestDispatched());
    }

    /// Made once, as the transitions of an entity type share its event types. The intermediate event types are
    /// `validResponse` and `invalidResponse`, which choose one of the leaves: `requestAccepted`,
    /// `validResponseAndRejected`, `validResponseAndUnknown`, `invalidResponseAndRejected` and
    /// `invalidResponseAndUnknown`.
    record ShapeEventTypes<RQ, RS>(
        EventType<HttpRequest<RQ>, Tuple2<HttpRequest<RQ>, UUID>> requestDispatched,
        EventType<BatchedRequest<RQ>, Tuple2<HttpRequest<RQ>, UUID>> batchedRequestDispatched,
        EventType<HttpResponse<RS>, HttpResponse<RS>> validResponse,
        EventType<Tuple2<HttpResponse<byte[]>, String>, Tuple2<HttpResponse<byte[]>, String>> invalidResponse,
        EventType<HttpResponse<RS>, HttpResponse<RS>> requestAccepted,
        EventType<HttpResponse<RS>, HttpResponse<RS>> validResponseAndRejected,
        EventType<HttpResponse<RS>, HttpResponse<RS>> validResponseAndUnknown,
        EventType<Tuple2<HttpResponse<byte[]>, String>, HttpResponse<byte[]>> invalidResponseAndRejected,
        EventType<Tuple2<HttpResponse<byte[]>, String>, HttpResponse<byte[]>> invalidResponseAndUnknown
    ) {

      static <RQ, RS> ShapeEventTypes<RQ, RS> of(DataType<RQ> requestPayloadType, DataType<RS> responsePayloadType) {
        return new ShapeEventTypes<>(
            EventType.of(
                "Request dispatched",
                UUID.fromString("3f22bfef-dcb4-4560-8b88-6b5040433319"),
                HttpDataType.forRequest(requestPayloadType),
                DataType.tuple(HttpDataType.forRequest(requestPayloadType), DataType.uuid())
            ),
            EventType.of(
                "Batched request dispatched",
                UUID.fromString("6c2e8f4b-1a7d-4f3e-b5c9-8e0d2a4f6b13"),
                BatchedRequest.dataType(requestPayloadType),
                DataType.tuple(HttpDataType.forRequest(requestPayloadType), DataType.uuid())
            ),
            EventType.of(
                "Valid response received",
                UUID.fromString("c9fcf4d6-95f8-418f-aa6b-c3d987d3a3c3"),
                HttpDataType.forResponse(responsePayloadType),
                HttpDataType.forResponse(responsePayloadType)
            ),
            EventType.of(
                "Invalid response received",
                UUID.fromString("3bd020c3-caf8-4a9b-a10c-d818f98a6de7"),
                DataType.tuple(HttpDataType.forResponse(), DataType.string()),
                DataType.tuple(HttpDataType.forResponse(), DataType.string())
            ),
            EventType.of(
                "Request accepted",
                RequestAcceptedId,
                HttpDataType.forResponse(responsePayloadType),
                HttpDataType.forResponse(responsePayloadType)
            ),
            EventType.of(
                "Request rejected",
                UUID.fromString("5362567f-792e-4f8a-81d6-3b201d44d3f0"),
                HttpDataType.forResponse(responsePayloadType),
                HttpDataType.forResponse(responsePayloadType)
            ),
            EventType.of(
                "Valid response received with unknown status",
                UUID.fromString("0059d0cc-e7ec-4f84-beb0-1870d00937d2"),
                HttpDataType.forResponse(responsePayloadType),
                HttpDataType.forResponse(responsePayloadType)
            ),
            EventType.of(
                "Request rejected",
                UUID.fromString("402f9bf4-855c-4383-ac54-3375f9d156d1"),
                DataType.tuple(HttpDataType.forResponse(), DataType.string()),
                HttpDataType.forResponse()
            ),
            EventType.of(
                "Invalid response received with unknown status",
                UUID.fromString("ecfb2c9d-178b-4c3e-b09e-c580e09b01b4"),
                DataType.tuple(HttpDataType.forResponse(), DataType.string()),
                HttpDataType.forResponse()
            )
        );
      }
    }
  }

  @Override
  public EventType<HttpRequest<RQ>, ?> requestDispatched() {
    return shape.eventTypes().requestDispatched();
  }

  @Override
  public EventType<BatchedRequest<RQ>, ?> batchedRequestDispatched() {
    return shape.eventTypes().batchedRequestDispatched();
  }

  /// Rolls this request back with data of type `RI`. The rollback request is dispatched by the rollback on accepted
  /// entity type if this request was accepted, and by the rollback on unknown entity type if its outcome is unknown.
  @SuppressWarnings("unchecked")
  public <RI> EventType<RI, Void> rollbackDispatched() {
    return (EventType<RI, Void>) rollbackDispatched;
  }

  @Override
  public DataType<RQ> requestPayloadType() {
    return shape.requestPayloadType();
  }

  @Override
  public DataType<?> responsePayloadType() {
    return shape.responsePayloadType();
  }

  @Override
  public HttpRequest<RQ> request(EventLog log) {
    return shape.dispatched(log).t1();
  }

  @Override
  public HttpResponse<?> response(EventLog log) {
    return response(shape, log);
  }

  private <RS> HttpResponse<RS> response(Shape<?, ?, ?, ?, ?, ?, ?, ?, RS> shape, EventLog log) {
    return log.oneIfExists(shape.eventTypes().requestAccepted())
        .orElse(log.oneIfExists(shape.eventTypes().validResponseAndRejected())
            .orElse(log.oneIfExists(shape.eventTypes().validResponseAndUnknown()).orElse(null)));
  }

  public AtLeastOnce<RRQ> rollbackOnAcceptedOutbox() {
    return rollbackOnAcceptedOutbox;
  }

  public AtLeastOnce<RRQ> rollbackOnUnknownOutbox() {
    return rollbackOnUnknownOutbox;
  }

  /// An at-most-once request of the shape, which [AtMostOnceBuilder] builds, with the rollback outboxes created by the
  /// suppliers, given the outbox request, or none if a supplier is null
  AtMostOnce(
      String name,
      UUID id,
      Shape<?, ?, ?, ?, ?, ?, ?, RQ, ?> shape,
      Function<AtMostOnce<RQ, RRQ>, AtLeastOnce<RRQ>> rollbackOnAcceptedOutboxSupplier,
      Function<AtMostOnce<RQ, RRQ>, AtLeastOnce<RRQ>> rollbackOnUnknownOutboxSupplier
  ) {
    this.name = name;
    this.id = id;
    this.transitionsCreator = outbox -> outbox.transitions(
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
      AtMostOnce<RQ, RRQ> outbox,
      Function<AtMostOnce<RQ, RRQ>, Map<State, List<TransitionModel<?, ?>>>> transitionsCreator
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

  private <RI, RRI, T1, T2, T3, T4, T5, T6, T7, RS> Map<State, List<TransitionModel<?, ?>>> transitions(
      Shape<T1, T2, T3, T4, T5, T6, T7, RQ, RS> shape,
      Function<AtLeastOnce<RRQ>, EventType<RRI, ?>> rollbackRequestDispatched,
      BiFunction<DispatchContext, Tuple2<RI, HttpRequest<RQ>>, Mono<RRI>> rollbackMessageCreator
  ) {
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

                .trigger(shape.forward()).with(d -> shape.forward().message(toHttpRequest(d.t1().t1(), shape.requestPayloadType())))
                .trigger(TimeoutExpired).after(_ -> shape.inflightTimeout())
                .output(d -> tuple(d.t1().t1(), d.t1().t2().entityId())).masked(d -> tuple(shape.maskedRequest(d.t1()), d.t2())),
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

                .trigger(shape.forward()).with(d -> shape.forward().message(toHttpRequest(d.t1().t1().t1(), shape.requestPayloadType())))
                .trigger(TimeoutExpired).after(_ -> shape.inflightTimeout())
                .output(d -> tuple(d.t1().t1().t1(), d.t1().t1().t2().entityId())).masked(d -> tuple(shape.maskedRequest(d.t1()), d.t2()))
        ),
        InFlight, list(
            rollbackOnUnknownOutbox != null ?
                onEvent(this.<RI>rollbackDispatched()).to(RolledBack)
                    .assemble(c -> tuple(rollbackContext(c), tuple(c.input(), shape.dispatched(c.log()).t1())))
                    .trigger(rollbackRequestDispatched.apply(rollbackOnUnknownOutbox))
                    .withReactive(d -> rollbackMessageCreator.apply(d.t1(), d.t2()))
                    .on(rollbackOnUnknownOutbox)
                    .identifiedBy(newEntityId())
                    .output() : null,
            shape.callbacks().onNotSent() != null ?
                onEvent(ConnectionFailed).to(Failed).severity(Severity.Warning)
                    .assemble(c -> c.log().entityType())
                    .trigger(shape.callbacks().onNotSent().eventType())
                    .with(shape.callbacks().onNotSent().dataAdapter())
                    .on(shape.processType())
                    .identifiedBy(entityIdFromSession())
                    .output() :
                onEvent(ConnectionFailed).to(Failed).severity(Severity.Warning).output(),
            shape.callbacks().onNotSent() != null ?
                onEvent(NotSentInTime).to(Failed).severity(Severity.Warning)
                    .assemble(c -> tuple(c.log().entityType(), shape.dispatched(c.log()).t2()))
                    .trigger(shape.callbacks().onNotSent().eventType())
                    .with(d -> shape.callbacks().onNotSent().dataAdapter().apply(d.t1()))
                    .on(shape.processType())
                    .identifiedBy(d -> entityId(d.t2()))
                    .output() :
                onEvent(NotSentInTime).to(Failed).severity(Severity.Warning).output(),
            shape.callbacks().onNotSent() != null ?
                onEvent(NotStarted).to(Failed).severity(Severity.Warning)
                    .assemble(c -> tuple(c.log().entityType(), shape.dispatched(c.log()).t2()))
                    .trigger(shape.callbacks().onNotSent().eventType())
                    .with(d -> shape.callbacks().onNotSent().dataAdapter().apply(d.t1()))
                    .on(shape.processType())
                    .identifiedBy(d -> entityId(d.t2()))
                    .output() :
                onEvent(NotStarted).to(Failed).severity(Severity.Warning).output(),
            shape.callbacks().onNotSent() != null ?
                onEvent(AccessTokenUnavailable).to(Failed).severity(Severity.Warning)
                    .assemble(c -> tuple(c.log().entityType(), shape.dispatched(c.log()).t2()))
                    .trigger(shape.callbacks().onNotSent().eventType())
                    .with(d -> shape.callbacks().onNotSent().dataAdapter().apply(d.t1()))
                    .on(shape.processType())
                    .identifiedBy(d -> entityId(d.t2()))
                    .output() :
                onEvent(AccessTokenUnavailable).to(Failed).severity(Severity.Warning).output(),
            shape.callbacks().onMissingResponse() != null ?
                onEvent(ConnectionDropped).to(Unknown)
                    .assemble(c -> c.log().entityType())
                    .trigger(shape.callbacks().onMissingResponse().eventType())
                    .with(shape.callbacks().onMissingResponse().dataAdapter())
                    .on(shape.processType())
                    .identifiedBy(entityIdFromSession())
                    .output() :
                onEvent(ConnectionDropped).to(Unknown).output(),
            shape.callbacks().onMissingResponse() != null ?
                onEvent(ExchangeFailed).to(Unknown)
                    .assemble(c -> tuple(c.log().entityType(), shape.dispatched(c.log()).t2()))
                    .trigger(shape.callbacks().onMissingResponse().eventType())
                    .with(d -> shape.callbacks().onMissingResponse().dataAdapter().apply(d.t1()))
                    .on(shape.processType())
                    .identifiedBy(d -> entityId(d.t2()))
                    .output() :
                onEvent(ExchangeFailed).to(Unknown).output(),
            shape.callbacks().onMissingResponse() != null ?
                onEvent(TimeoutExpired).to(Unknown)
                    .assemble(c -> tuple(c.log().entityType(), shape.dispatched(c.log()).t2()))
                    .trigger(shape.callbacks().onMissingResponse().eventType())
                    .with(d -> shape.callbacks().onMissingResponse().dataAdapter().apply(d.t1()))
                    .on(shape.processType())
                    .identifiedBy(d -> entityId(d.t2()))
                    .output() :
                onEvent(TimeoutExpired).to(Unknown).output(),
            onEvent(ResponseReceived).to(Intermediate)
                .assemble(c -> tuple(
                    c.input(),
                    shape.rules().requestAwareContentParser() != null ?
                        shape.rules().requestAwareContentParser().apply(
                            shape.dispatched(c.log()).t1(),
                            c.input()
                        ) :
                        shape.rules().contentParser().apply(c.input())
                ))
                .when(d -> d.t2().isValid())
                .then(
                    onEvent(shape.eventTypes().validResponse()).to(Intermediate)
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
                                    .output(d -> d.t1()).masked(shape::maskedResponse) :
                                onEvent(shape.eventTypes().requestAccepted()).to(Accepted)
                                    .assembleInput()
                                    .output(d -> d).masked(shape::maskedResponse)
                        )
                        .when(shape.rules().isRejected())
                        .then(
                            shape.callbacks().onFailure() != null ?
                                onEvent(shape.eventTypes().validResponseAndRejected()).to(Failed)
                                    .assembleInput()
                                    .trigger(shape.callbacks().onFailure().eventType())
                                    .with(shape.callbacks().onFailure().dataAdapter())
                                    .on(shape.processType())
                                    .identifiedBy(entityIdFromSession())
                                    .output(d -> d.t1()).masked(shape::maskedResponse) :
                                onEvent(shape.eventTypes().validResponseAndRejected()).to(Failed)
                                    .assembleInput()
                                    .output(d -> d).masked(shape::maskedResponse)
                        )
                        .otherwise(
                            shape.callbacks().onValidResponseUnknown() != null ?
                                onEvent(shape.eventTypes().validResponseAndUnknown()).to(Unknown)
                                    .assembleInput()
                                    .trigger(shape.callbacks().onValidResponseUnknown().eventType())
                                    .with(shape.callbacks().onValidResponseUnknown().dataAdapter())
                                    .on(shape.processType())
                                    .identifiedBy(entityIdFromSession())
                                    .output(d -> d.t1()).masked(shape::maskedResponse) :
                                onEvent(shape.eventTypes().validResponseAndUnknown()).to(Unknown)
                                    .assembleInput()
                                    .output(d -> d).masked(shape::maskedResponse)
                        ),
                    d -> new HttpResponse<>(
                        d.t1().statusCode(),
                        d.t1().reasonPhrase(),
                        d.t1().headers(),
                        d.t2().validValue()
                    )
                ).otherwise(
                    onEvent(shape.eventTypes().invalidResponse()).to(Intermediate)
                        .assembleInput()
                        .when(shape.rules().isRejectedByInvalidResponse())
                        .then(
                            shape.callbacks().onInvalidResponseRejection() != null ?
                                onEvent(shape.eventTypes().invalidResponseAndRejected()).to(Failed)
                                    .assembleInput()
                                    .trigger(shape.callbacks().onInvalidResponseRejection().eventType())
                                    .with(shape.callbacks().onInvalidResponseRejection().dataAdapter())
                                    .on(shape.processType())
                                    .identifiedBy(entityIdFromSession())
                                    .output(d -> d.t1().t1()).masked(shape.masking()::mask) :
                                onEvent(shape.eventTypes().invalidResponseAndRejected()).to(Failed)
                                    .assembleInput()
                                    .output(d -> d.t1()).masked(shape.masking()::mask)
                        )
                        .otherwise(
                            shape.callbacks().onInvalidResponseUnknown() != null ?
                                onEvent(shape.eventTypes().invalidResponseAndUnknown()).to(Unknown)
                                    .assembleInput()
                                    .trigger(shape.callbacks().onInvalidResponseUnknown().eventType())
                                    .with(shape.callbacks().onInvalidResponseUnknown().dataAdapter())
                                    .on(shape.processType())
                                    .identifiedBy(entityIdFromSession())
                                    .output(d -> d.t1().t1()).masked(shape.masking()::mask) :
                                onEvent(shape.eventTypes().invalidResponseAndUnknown()).to(Unknown)
                                    .assembleInput()
                                    .output(d -> d.t1()).masked(shape.masking()::mask)
                        ),
                    d -> tuple(d.t1(), d.t2().invalidReason())
                )
        ),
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
    return new DispatchContext(c.triggerEvent().entityId(), c.correlationId(), c.timestamp());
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
  /// rollback request message created by the given rollback message creator, from the data the rollback is dispatched
  /// with (of type `RI`) and the request being rolled back, and the context of the process rolling the request back.
  /// Requests are triggered on the copy instead of this, so it is the one the state machine runs. The copy is made once
  /// for each rollback message creator, so dispatchers with the same creator share it, while copies with different
  /// creators are different entity types with the same id, of which a state machine runs one.
  public <RI> AtMostOnce<RQ, RRQ> withRollback(
      BiFunction<DispatchContext, Tuple2<RI, HttpRequest<RQ>>, Mono<HttpRequest<RRQ>>> rollbackMessageCreator
  ) {
    return copy(false, rollbackMessageCreator, outbox -> outbox.transitions(outbox.shape, AtLeastOnce::requestDispatched, rollbackMessageCreator));
  }

  /// As [#withRollback(BiFunction)], with the rollback requests dispatched as part of a batch.
  public <RI> AtMostOnce<RQ, RRQ> withBatchedRollback(
      BiFunction<DispatchContext, Tuple2<RI, HttpRequest<RQ>>, Mono<BatchedRequest<RRQ>>> rollbackMessageCreator
  ) {
    return copy(true, rollbackMessageCreator, outbox -> outbox.transitions(outbox.shape, AtLeastOnce::batchedRequestDispatched, rollbackMessageCreator));
  }

  /// The copy with the rollback message creator, made the first time it is asked for
  private AtMostOnce<RQ, RRQ> copy(
      boolean batched,
      Object rollbackMessageCreator,
      Function<AtMostOnce<RQ, RRQ>, Map<State, List<TransitionModel<?, ?>>>> transitionsCreator
  ) {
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

  enum States implements State {
    InFlight,
    Failed,
    Accepted,
    Unknown,
    RolledBack
  }

  private static List<TransitionModel<?, ?>> list(TransitionModel<?, ?>... transitions) {
    ArrayList<TransitionModel<?, ?>> list = new ArrayList<>(transitions.length);
    for (TransitionModel<?, ?> transition : transitions) {
      if (transition != null) list.add(transition);
    }
    return list;
  }

}
