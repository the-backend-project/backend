package com.github.thxmasj.backend.http.outbox;

import static com.github.thxmasj.backend.core.EntitySelector.entityId;
import static com.github.thxmasj.backend.core.EntitySelector.newEntityId;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static com.github.thxmasj.backend.core.Tuples.tuple;
import static com.github.thxmasj.backend.http.outbox.AtLeastOnce.States.Accepted;
import static com.github.thxmasj.backend.http.outbox.AtLeastOnce.States.Compensating;
import static com.github.thxmasj.backend.http.outbox.AtLeastOnce.States.Dead;
import static com.github.thxmasj.backend.http.outbox.AtLeastOnce.States.InFlight;
import static com.github.thxmasj.backend.http.outbox.AtLeastOnce.States.Intermediate;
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
import com.github.thxmasj.backend.http.outbox.HttpOutboxRequest.BatchedRequest;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;

public final class AtLeastOnce<RQ> implements HttpOutboxRequest<RQ> {

  private final String name;
  private final UUID id;
  private final Shape<RQ, ?, ?> shape;
  private final Memoized<Map<State, List<TransitionModel<?, ?>>>> transitions;

  private record Shape<RQ, RS, S>(
      DataType<RQ> requestPayloadType,
      DataType<RS> responsePayloadType,
      BiFunction<TransitionContext<Void>, HttpRequest<RQ>, HttpRequest<RQ>> repeatMessageCreator,
      ForwardAction forward,
      Duration inflightTimeout,
      com.github.thxmasj.backend.core.EntityType processType,
      Callback<HttpResponse<RS>, S> onSuccess,
      Function<HttpResponse<byte[]>, Validated<RS>> contentParser,
      BiFunction<HttpRequest<RQ>, HttpResponse<byte[]>, Validated<RS>> requestAwareContentParser,
      Predicate<HttpResponse<RS>> isAccepted,
      Predicate<HttpResponse<RS>> isFailureTransient,
      Predicate<Tuple2<HttpResponse<byte[]>, String>> isRejectedByInvalidResponse,
      Predicate<Tuple2<HttpResponse<byte[]>, String>> isFailureByInvalidResponseTransient,
      Predicate<RetryContext> isAttemptAvailable,
      Function<RetryContext, Duration> backoffAlgorithm,
      ShapeEventTypes<RQ, RS> eventTypes
  ) {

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

    /// The request message and the process id of the dispatched request, whether batched or not.
    Tuple2<HttpRequest<RQ>, UUID> dispatched(EventLog log) {
      return log.one(eventTypes.requestDispatched(), eventTypes.batchedRequestDispatched());
    }

    Optional<Tuple2<HttpRequest<RQ>, UUID>> dispatchedIfExists(EventLog log) {
      return log.oneIfExists(eventTypes.requestDispatched())
          .or(() -> log.oneIfExists(eventTypes.batchedRequestDispatched()));
    }

    /// Made once, as the transitions of an entity type share its event types. The intermediate event types are
    /// `validResponse`, `invalidResponse` and `invalidResponseAndRejected`, which choose another, e.g. one of the
    /// leaves `requestAccepted` and `invalidResponseAndUnknown`.
    ///
    /// @param validResponse the valid response, and whether the request has been accepted before, i.e. is accepted
    ///                      again after a redispatch
    record ShapeEventTypes<RQ, RS>(
        EventType<RetryContext, Void> retryScheduled,
        EventType<Void, Void> attemptsExhausted,
        EventType<HttpRequest<RQ>, Tuple2<HttpRequest<RQ>, UUID>> requestDispatched,
        EventType<BatchedRequest<RQ>, Tuple2<HttpRequest<RQ>, UUID>> batchedRequestDispatched,
        EventType<Void, HttpRequest<RQ>> requestRedispatched,
        EventType<HttpResponse<RS>, Tuple2<HttpResponse<RS>, Boolean>> validResponse,
        EventType<HttpResponse<RS>, HttpResponse<RS>> requestReceivedAndRejected,
        EventType<Void, HttpResponse<RS>> requestReceivedAndRejectedTransiently,
        EventType<HttpResponse<RS>, HttpResponse<RS>> requestReceivedAndRejectedPermanently,
        EventType<Tuple2<HttpResponse<byte[]>, String>, HttpResponse<byte[]>> invalidResponseAndRejectedPermanently,
        EventType<HttpResponse<RS>, HttpResponse<RS>> requestAccepted,
        EventType<Tuple2<HttpResponse<byte[]>, String>, Tuple2<HttpResponse<byte[]>, String>> invalidResponse,
        EventType<Tuple2<HttpResponse<byte[]>, String>, HttpResponse<byte[]>> invalidResponseAndRejected,
        EventType<Void, HttpResponse<byte[]>> invalidResponseAndRejectedTransiently,
        EventType<Void, HttpResponse<byte[]>> invalidResponseAndUnknown
    ) {

      static <RQ, RS> ShapeEventTypes<RQ, RS> of(DataType<RQ> requestPayloadType, DataType<RS> responsePayloadType) {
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
                HttpDataType.forRequest(requestPayloadType),
                DataType.tuple(HttpDataType.forRequest(requestPayloadType), DataType.uuid())
            ),
            EventType.of(
                "Batched request dispatched",
                UUID.fromString("a0f1c0d9-3d55-4a0e-9a8f-5d3a6d9c2b71"),
                BatchedRequest.dataType(requestPayloadType),
                DataType.tuple(HttpDataType.forRequest(requestPayloadType), DataType.uuid())
            ),
            EventType.of(
                "Request redispatched",
                UUID.fromString("a4be4a1a-2b51-42f5-851d-ea3d74504633"),
                DataType.none(),
                HttpDataType.forRequest(requestPayloadType)
            ),
            EventType.of(
                "Valid response received",
                UUID.fromString("c9fcf4d6-95f8-418f-aa6b-c3d987d3a3c3"),
                DataType.unknown(),
                DataType.unknown()
            ),
            EventType.of(
                "Request rejected",
                UUID.fromString("5362567f-792e-4f8a-81d6-3b201d44d3f0"),
                DataType.unknown(),
                HttpDataType.forResponse(responsePayloadType)
            ),
            EventType.of(
                "Request rejected transiently",
                UUID.fromString("bcdf93f4-657d-4b26-b165-74279a5ea477"),
                DataType.unknown(),
                HttpDataType.forResponse(responsePayloadType)
            ),
            EventType.of(
                "Request rejected permanently",
                UUID.fromString("94b1169f-8e09-45d5-bdff-cae9b146db30"),
                DataType.unknown(),
                HttpDataType.forResponse(responsePayloadType)
            ),
            EventType.of(
                "Invalid response received, request rejected permanently",
                UUID.fromString("94eca92d-a229-4aa9-bc02-48260fa1bbf0"),
                DataType.unknown(),
                HttpDataType.forResponse()
            ),
            EventType.of(
                "Request accepted",
                RequestAcceptedId,
                HttpDataType.forResponse(responsePayloadType),
                HttpDataType.forResponse(responsePayloadType)
            ),
            EventType.of(
                "Invalid response received",
                UUID.fromString("3bd020c3-caf8-4a9b-a10c-d818f98a6de7"),
                DataType.unknown()
            ),
            EventType.of(
                "Invalid response received, request rejected",
                UUID.fromString("402f9bf4-855c-4383-ac54-3375f9d156d1"),
                DataType.unknown(),
                HttpDataType.forResponse()
            ),
            EventType.of(
                "Invalid response received, request rejected transiently",
                UUID.fromString("9f121370-4b8d-4a08-a7ef-30555c1e1f48"),
                DataType.unknown(),
                HttpDataType.forResponse()
            ),
            EventType.of(
                "Invalid response received with unknown status",
                UUID.fromString("ecfb2c9d-178b-4c3e-b09e-c580e09b01b4"),
                DataType.unknown(),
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

  /// Sends the request again, when it has been accepted or is dead, as a retry would: what the repeat message creator
  /// makes of the dispatched request, with the headers the forwarder adds. The request is in flight again, with the
  /// inflight timeout and the retries of the first attempt, which count from when it was dispatched. If it is accepted,
  /// the success callback is triggered unless the request was accepted before, and if it is rejected permanently or its
  /// attempts run out, it is dead. Select the request by [HttpOutboxRequest#dispatchedBy].
  public EventType<Void, HttpRequest<RQ>> requestRedispatched() {
    return shape.eventTypes().requestRedispatched();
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
    return request(false, shape, log);
  }

  public boolean scheduledRedispatch(EventLog log) {
    return log.exists(shape.eventTypes().retryScheduled());
  }

  public HttpRequest<RQ> redispatchedRequest(EventLog log) {
    return log.oneIfExists(shape.eventTypes().requestRedispatched()).orElse(null);
  }

  public HttpRequest<RQ> request(boolean optional, EventLog log) {
    return request(optional, shape, log);
  }

  private HttpRequest<RQ> request(boolean optional, Shape<RQ, ?, ?> shape, EventLog log) {
    return optional ?
        log.oneIfExists(shape.eventTypes().requestRedispatched())
            .orElse(shape.dispatchedIfExists(log).map(d -> d.t1()).orElse(null)) :
        shape.dispatched(log).t1();
  }

  @Override
  public HttpResponse<?> response(EventLog log) {
    return response(shape, log);
  }

  private <RS> HttpResponse<RS> response(Shape<RQ, RS, ?> shape, EventLog log) {
    return log.oneIfExists(shape.eventTypes().requestAccepted())
        .orElse(log.oneIfExists(shape.eventTypes().invalidResponseAndRejectedPermanently())
            .map(d -> new HttpResponse<>(d.statusCode(), d.reasonPhrase(), d.headers(), (RS) null))
            .orElse(log.oneIfExists(shape.eventTypes().requestReceivedAndRejectedPermanently())
                .orElse(null)));
  }

  public record RetryContext(
      ZonedDateTime enqueueTime,
      ZonedDateTime now,
      long attemptNumber
  ) {}

  public <S, RS> AtLeastOnce(
      String name,
      UUID id,
      DataType<RQ> requestPayloadType,
      DataType<RS> responsePayloadType,
      BiFunction<TransitionContext<Void>, HttpRequest<RQ>, HttpRequest<RQ>> repeatMessageCreator,
      HttpClient forwarder,
      Duration inflightTimeout,
      com.github.thxmasj.backend.core.EntityType processType,
      Callback<HttpResponse<RS>, S> onSuccess,
      Function<HttpResponse<byte[]>, Validated<RS>> contentParser,
      BiFunction<HttpRequest<RQ>, HttpResponse<byte[]>, Validated<RS>> requestAwareContentParser,
      Predicate<HttpResponse<RS>> isAccepted,
      Predicate<HttpResponse<RS>> isFailureTransient,
      Predicate<Tuple2<HttpResponse<byte[]>, String>> isRejectedByInvalidResponse,
      Predicate<Tuple2<HttpResponse<byte[]>, String>> isFailureByInvalidResponseTransient,
      Predicate<RetryContext> isAttemptAvailable,
      Function<RetryContext, Duration> backoffAlgorithm
  ) {
    this.name = name;
    this.id = id;
    this.transitions = new Memoized<>(this::createTransitions, "transitions of " + name);
    this.shape = new Shape<>(
        requestPayloadType,
        responsePayloadType,
        repeatMessageCreator,
        new ForwardAction(forwarder, inflightTimeout),
        inflightTimeout,
        processType,
        onSuccess,
        contentParser,
        requestAwareContentParser,
        isAccepted,
        isFailureTransient,
        isRejectedByInvalidResponse,
        isFailureByInvalidResponseTransient,
        isAttemptAvailable,
        backoffAlgorithm,
        Shape.ShapeEventTypes.of(requestPayloadType, responsePayloadType)
    );
  }

  public Map<State, List<TransitionModel<?, ?>>> inflightTransitions() {
    return inflightTransitions(shape);
  }

  private <RS, S> Map<State, List<TransitionModel<?, ?>>> inflightTransitions(
      Shape<RQ, RS, S> shape
  ) {
    return Map.of(
        InFlight, List.of(
            onEvent(ConnectionFailed).to(Intermediate)
                .assemble(shape.retry())
                .when(shape.isAttemptAvailable)
                .then(
                    onEvent(shape.eventTypes().retryScheduled()).to(Compensating)
                        .assembleInput()
                        .trigger(shape.eventTypes().requestRedispatched()).after(shape.backoffAlgorithm)
                        .output(),
                    d -> d
                )
                .otherwise(attemptsExhaustedTransition(shape), _ -> null),
            onEvent(NotSentInTime).to(Intermediate)
                .assemble(shape.retry())
                .when(shape.isAttemptAvailable)
                .then(
                    onEvent(shape.eventTypes().retryScheduled()).to(Compensating)
                        .assembleInput()
                        .trigger(shape.eventTypes().requestRedispatched()).after(shape.backoffAlgorithm)
                        .output(),
                    d -> d
                )
                .otherwise(attemptsExhaustedTransition(shape), _ -> null),
            onEvent(NotStarted).to(Intermediate)
                .assemble(shape.retry())
                .when(shape.isAttemptAvailable)
                .then(
                    onEvent(shape.eventTypes().retryScheduled()).to(Compensating)
                        .assembleInput()
                        .trigger(shape.eventTypes().requestRedispatched()).after(shape.backoffAlgorithm)
                        .output(),
                    d -> d
                )
                .otherwise(attemptsExhaustedTransition(shape), _ -> null),
            onEvent(AccessTokenUnavailable).to(Intermediate)
                .assemble(shape.retry())
                .when(shape.isAttemptAvailable)
                .then(
                    onEvent(shape.eventTypes().retryScheduled()).to(Compensating)
                        .assembleInput()
                        .trigger(shape.eventTypes().requestRedispatched()).after(shape.backoffAlgorithm)
                        .output(),
                    d -> d
                )
                .otherwise(attemptsExhaustedTransition(shape), _ -> null),
            onEvent(ConnectionDropped).to(Intermediate)
                .assemble(shape.retry())
                .when(shape.isAttemptAvailable)
                .then(
                    onEvent(shape.eventTypes().retryScheduled()).to(Compensating)
                        .assembleInput()
                        .trigger(shape.eventTypes().requestRedispatched()).after(shape.backoffAlgorithm)
                        .output(),
                    d -> d
                )
                .otherwise(attemptsExhaustedTransition(shape), _ -> null),
            onEvent(ExchangeFailed).to(Intermediate)
                .assemble(shape.retry())
                .when(shape.isAttemptAvailable)
                .then(
                    onEvent(shape.eventTypes().retryScheduled()).to(Compensating)
                        .assembleInput()
                        .trigger(shape.eventTypes().requestRedispatched()).after(shape.backoffAlgorithm)
                        .output(),
                    d -> d
                )
                .otherwise(attemptsExhaustedTransition(shape), _ -> null),
            onEvent(TimeoutExpired).to(Intermediate)
                .assemble(shape.retry())
                .when(shape.isAttemptAvailable())
                .then(
                    onEvent(shape.eventTypes().retryScheduled()).to(Compensating)
                        .assembleInput()
                        .trigger(shape.eventTypes().requestRedispatched()).after(shape.backoffAlgorithm)
                        .output(),
                    d -> d
                )
                .otherwise(attemptsExhaustedTransition(shape), _ -> null),
            onEvent(ResponseReceived).to(Intermediate)
                .assemble(c -> tuple(
                    c.input(),
                    shape.requestAwareContentParser != null ?
                        shape.requestAwareContentParser.apply(
                            shape.dispatched(c.log()).t1(),
                            c.input()
                        ) :
                        shape.contentParser.apply(c.input())
                ))
                .when(d -> d.t2().isValid())
                .then(
                    validResponseTransition(shape),
                    d -> new HttpResponse<>(
                        d.t1().statusCode(),
                        d.t1().reasonPhrase(),
                        d.t1().headers(),
                        d.t2().validValue()
                    )
                ).otherwise(
                    onEvent(shape.eventTypes().invalidResponse()).to(Intermediate)
                        .assembleInput()
                        .when(shape.isRejectedByInvalidResponse)
                        .then(
                            onEvent(shape.eventTypes().invalidResponseAndRejected()).to(Dead)
                                .assembleInput()
                                .when(shape.isFailureByInvalidResponseTransient)
                                .then(
                                    onEvent(shape.eventTypes().invalidResponseAndRejectedTransiently()).to(Intermediate)
                                        .assemble(shape.retry())
                                        .when(shape.isAttemptAvailable())
                                        .then(
                                            onEvent(shape.eventTypes().retryScheduled()).to(Compensating)
                                                .assembleInput()
                                                .trigger(shape.eventTypes().requestRedispatched()).after(shape.backoffAlgorithm)
                                                .output(),
                                            d -> d
                                        )
                                        .otherwise(attemptsExhaustedTransition(shape), _ -> null),
                                    _ -> null
                                )
                                .otherwise(
                                    onEvent(shape.eventTypes().invalidResponseAndRejectedPermanently()).to(Dead)
                                        .severity(Severity.Error)
                                        .assembleInput()
                                        .output(d -> d.t1())
                                )
                        )
                        .otherwise(
                            onEvent(shape.eventTypes().invalidResponseAndUnknown()).to(Intermediate)
                                .assemble(shape.retry())
                                .when(shape.isAttemptAvailable())
                                .then(
                                    onEvent(shape.eventTypes().retryScheduled()).to(Compensating)
                                        .assembleInput()
                                        .trigger(shape.eventTypes().requestRedispatched()).after(shape.backoffAlgorithm())
                                        .output(),
                                    d -> d
                                )
                                .otherwise(attemptsExhaustedTransition(shape), _ -> null),
                            _ -> null
                        ),
                    d -> tuple(d.t1(), d.t2().invalidReason())
                )
        ),
        Compensating, List.of(redispatchTransition(shape)),
        Intermediate, List.of(),
        Accepted, List.of(redispatchTransition(shape)),
        Dead, List.of(redispatchTransition(shape))
    );
  }

  /// The request is sent again, as the repeat message creator makes it of the dispatched request, whether by a retry or
  /// on demand when it has been accepted or given up
  private TransitionModel<Void, HttpRequest<RQ>> redispatchTransition(Shape<RQ, ?, ?> shape) {
    return onEvent(shape.eventTypes().requestRedispatched()).to(InFlight)
        .assemble(c -> shape.repeatMessageCreator().apply(c, shape.dispatched(c.log()).t1()))
        .trigger(shape.forward()).with(d -> shape.forward().message(toHttpRequest(d, shape.requestPayloadType())))
        .trigger(TimeoutExpired).after(_ -> shape.inflightTimeout())
        .output(d -> d);
  }

  /// The request is given up, as no attempt is available
  private TransitionModel<Void, Void> attemptsExhaustedTransition(Shape<RQ, ?, ?> shape) {
    return onEvent(shape.eventTypes().attemptsExhausted()).to(Dead).severity(Severity.Error).output();
  }

  private <RS, S> TransitionModel<HttpResponse<RS>, Tuple2<HttpResponse<RS>, Boolean>>
  validResponseTransition(
      Shape<RQ, RS, S> shape
  ) {
    return onEvent(shape.eventTypes().validResponse()).to(Intermediate)
            .assemble(c -> tuple(c.input(), c.log().exists(shape.eventTypes().requestAccepted())))
            .when(d -> shape.isAccepted.test(d.t1()) && !d.t2())
            .then(requestAcceptedTransition(shape), d -> d.t1())
            // A redispatched accepted request is accepted again without the success callback, which the process has had
            .when(d -> shape.isAccepted.test(d.t1()))
            .then(requestAcceptedAgainTransition(shape), d -> d.t1())
            .otherwise(requestReceivedAndRejectedTransition(shape), d -> d.t1());
  }

  private <RS, S> TransitionModel<HttpResponse<RS>, HttpResponse<RS>> requestAcceptedTransition(
      Shape<RQ, RS, S> shape
  ) {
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

  private <RS, S> TransitionModel<HttpResponse<RS>, HttpResponse<RS>> requestAcceptedAgainTransition(
      Shape<RQ, RS, S> shape
  ) {
    return onEvent(shape.eventTypes().requestAccepted()).to(Accepted)
        .assembleInput()
        .output(d -> d);
  }

  private <RS, S> TransitionModel<HttpResponse<RS>, HttpResponse<RS>> requestReceivedAndRejectedTransition(
      Shape<RQ, RS, S> shape
  ) {
    return onEvent(shape.eventTypes().requestReceivedAndRejected()).to(Intermediate)
        .assembleInput()
        .when(shape.isFailureTransient())
        .then(
            onEvent(shape.eventTypes().requestReceivedAndRejectedTransiently()).to(Intermediate)
                .assemble(shape.retry())
                .when(shape.isAttemptAvailable())
                .then(
                    onEvent(shape.eventTypes().retryScheduled()).to(Compensating)
                        .assembleInput()
                        .trigger(shape.eventTypes().requestRedispatched()).after(shape.backoffAlgorithm())
                        .output(),
                    d -> d
                )
                .otherwise(attemptsExhaustedTransition(shape), _ -> null),
            _ -> null
        )
        .otherwise(
            onEvent(shape.eventTypes().requestReceivedAndRejectedPermanently()).to(Dead).severity(Severity.Error)
                .assembleInput()
                .output(d -> d)
        );
  }

  public long attempts(EventLog log) {
    return shape.attempts(log);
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
    return transitions(shape);
  }

  private <RS, S> Map<State, List<TransitionModel<?, ?>>> transitions(Shape<RQ, RS, S> shape) {
    return HttpOutboxRequest.combine(
        Map.of(
            Begin, List.of(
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

                    .trigger(shape.forward)
                    .with(d -> shape.forward().message(toHttpRequest(d.t1().t1(), shape.requestPayloadType)))

                    .trigger(TimeoutExpired)
                    .after(_ -> shape.inflightTimeout)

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

                    .trigger(shape.forward)
                    .with(d -> shape.forward().message(toHttpRequest(d.t1().t1().t1(), shape.requestPayloadType)))

                    .trigger(TimeoutExpired)
                    .after(_ -> shape.inflightTimeout)

                    .output(d -> tuple(d.t1().t1().t1(), d.t1().t1().t2().entityId()))
            )
        ), inflightTransitions(shape)
    );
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
