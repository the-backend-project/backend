package com.github.thxmasj.backend.http.outbox;

import static com.github.thxmasj.backend.transport.outbox.EventTypes.InvalidReplyReceived;
import static com.github.thxmasj.backend.transport.outbox.EventTypes.RequestNotSent;
import static com.github.thxmasj.backend.transport.outbox.EventTypes.TimeoutExpired;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.Tuples.Tuple2;
import com.github.thxmasj.backend.core.Validated;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpResponse;
import com.github.thxmasj.backend.http.HttpDataType;
import com.github.thxmasj.backend.http.Masking;
import com.github.thxmasj.backend.transport.outbox.AtLeastOnce;
import com.github.thxmasj.backend.transport.outbox.AtMostOnce;
import com.github.thxmasj.backend.transport.outbox.AtMostOnceBuilder;
import com.github.thxmasj.backend.transport.outbox.Callback;
import com.github.thxmasj.backend.transport.outbox.Dispatcher;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;

/// Builder of [AtMostOnce] outboxes sending HTTP requests with an [HttpClient]. The settings are given in the fixed
/// order of the steps below, each step returning the next one, so that the order is enforced by the compiler. A step
/// which has a default is optional and can be skipped, as it also offers the settings of the steps following it.
///
/// The type of the request payload is introduced by [RequestPayloadTypeStep], the type of the response payload by
/// [ResponsePayloadTypeStep], and the type of the request payload of the rollback outboxes
/// by [RollbackOnAcceptedOutboxStep] or [RollbackOnUnknownOutboxStep]. Neither the input nor the rollback input is
/// created by the outbox request; see [Dispatcher].
public final class HttpAtMostOnceBuilder {

  private HttpAtMostOnceBuilder() {}

  static RequestPayloadTypeStep create() {
    return new WithNothing();
  }

  public interface RequestPayloadTypeStep {

    <RQ> ResponsePayloadTypeStep<RQ> requestPayloadType(DataType<RQ> requestPayloadType);
  }

  public interface ResponsePayloadTypeStep<RQ> {

    <RS> ForwarderStep<RQ, RS> responsePayloadType(DataType<RS> responsePayloadType);
  }

  public interface ForwarderStep<RQ, RS> {

    InflightTimeoutStep<RQ, RS> forwarder(HttpClient forwarder);
  }

  /// Optional: the inflight timeout defaults to ten seconds.
  public interface InflightTimeoutStep<RQ, RS> extends ProcessTypeStep<RQ, RS> {

    ProcessTypeStep<RQ, RS> inflightTimeout(Duration inflightTimeout);
  }

  /// Optional: the process entity type defaults to none, which is sufficient as long as no callback is given.
  public interface ProcessTypeStep<RQ, RS> extends OnNotSentStep<RQ, RS> {

    OnNotSentStep<RQ, RS> processType(EntityType processType);
  }

  /// Optional: the callback for a request which certainly wasn't sent, as its connection failed, it wasn't sent in time
  /// or no access token could be had for it, defaults to RequestNotSent.
  public interface OnNotSentStep<RQ, RS> extends OnMissingResponseStep<RQ, RS> {

    <S> OnMissingResponseStep<RQ, RS> onNotSent(EventType<S, ?> eventType, Function<EntityType, S> dataAdapter);

    OnMissingResponseStep<RQ, RS> onNotSent(EventType<Void, ?> eventType);

  }

  /// Optional: the missing response callback defaults to TimeoutExpired.
  public interface OnMissingResponseStep<RQ, RS> extends OnInvalidResponseRejectionStep<RQ, RS> {

    <S> OnInvalidResponseRejectionStep<RQ, RS> onMissingResponse(
        EventType<S, ?> eventType,
        Function<EntityType, S> dataAdapter
    );

    OnInvalidResponseRejectionStep<RQ, RS> onMissingResponse(EventType<Void, ?> eventType);
  }

  /// Optional: the invalid response rejection callback defaults to InvalidReplyReceived.
  public interface OnInvalidResponseRejectionStep<RQ, RS> extends OnInvalidResponseUnknownStep<RQ, RS> {

    <S> OnInvalidResponseUnknownStep<RQ, RS> onInvalidResponseRejection(
        EventType<S, ?> eventType,
        Function<Tuple2<HttpResponse<byte[]>, String>, S> dataAdapter
    );

    OnInvalidResponseUnknownStep<RQ, RS> onInvalidResponseRejection(EventType<Void, ?> eventType);
  }

  /// Optional: the invalid response unknown callback defaults to InvalidReplyReceived.
  public interface OnInvalidResponseUnknownStep<RQ, RS> extends ContentParserStep<RQ, RS> {

    <S> ContentParserStep<RQ, RS> onInvalidResponseUnknown(
        EventType<S, ?> eventType,
        Function<Tuple2<HttpResponse<byte[]>, String>, S> dataAdapter
    );

    ContentParserStep<RQ, RS> onInvalidResponseUnknown(EventType<Void, ?> eventType);
  }

  public interface ContentParserStep<RQ, RS> {

    OnSuccessStep<RQ, RS> contentParser(Function<HttpResponse<byte[]>, Validated<RS>> contentParser);

    OnSuccessStep<RQ, RS> contentParser(
        BiFunction<HttpRequest<RQ>, HttpResponse<byte[]>, Validated<RS>> contentParser
    );
  }

  /// Optional: the success callback defaults to none.
  public interface OnSuccessStep<RQ, RS> extends OnFailureStep<RQ, RS> {

    <S> OnFailureStep<RQ, RS> onSuccess(
        EventType<S, ?> eventType,
        Function<HttpResponse<RS>, S> dataAdapter
    );

    OnFailureStep<RQ, RS> onSuccess(EventType<Void, ?> eventType);
  }

  /// Optional: the failure callback defaults to none.
  public interface OnFailureStep<RQ, RS> extends OnValidResponseUnknownStep<RQ, RS> {

    <S> OnValidResponseUnknownStep<RQ, RS> onFailure(
        EventType<S, ?> eventType,
        Function<HttpResponse<RS>, S> dataAdapter
    );

    OnValidResponseUnknownStep<RQ, RS> onFailure(EventType<Void, ?> eventType);
  }

  /// Optional: the valid response unknown callback defaults to none.
  public interface OnValidResponseUnknownStep<RQ, RS> extends IsAcceptedStep<RQ, RS> {

    <S> IsAcceptedStep<RQ, RS> onValidResponseUnknown(
        EventType<S, ?> eventType,
        Function<HttpResponse<RS>, S> dataAdapter
    );

    IsAcceptedStep<RQ, RS> onValidResponseUnknown(EventType<Void, ?> eventType);
  }

  public interface IsAcceptedStep<RQ, RS> {

    IsRejectedStep<RQ, RS> isAccepted(Predicate<HttpResponse<RS>> isAccepted);
  }

  public interface IsRejectedStep<RQ, RS> {

    IsRejectedByInvalidResponseStep<RQ, RS> isRejected(Predicate<HttpResponse<RS>> isRejected);
  }

  public interface IsRejectedByInvalidResponseStep<RQ, RS> {

    RollbackOnAcceptedOutboxStep<RQ> isRejectedByInvalidResponse(
        Predicate<Tuple2<HttpResponse<byte[]>, String>> isRejectedByInvalidResponse
    );
  }

  /// Optional: the masking defaults to [Masking#CREDENTIALS], and the rollback on accepted entity type to none.
  public interface RollbackOnAcceptedOutboxStep<RQ> extends BuildStep<RQ, Void> {

    /// Masks what the masking gives of the request and the response in the event log, besides [Masking#CREDENTIALS],
    /// which every at-most-once request masks, e.g. the form fields of a token request and the body of its response.
    /// The request is sent and the response handled as they are: only the events stored are masked. An at-most-once
    /// request is never sent again, but what reads it from the event log later gets it masked: a request aware content
    /// parser, which parses the response in a later transaction, and the rollback message creator, which must then
    /// create what is masked itself, e.g. take a new access token rather than copy the request's `Authorization`.
    RollbackOnAcceptedOutboxStep<RQ> masking(Masking masking);

    /// Requests which aren't stored, see [AtMostOnce.NotStored]: neither the request nor its response is written to
    /// the event log, e.g. for a request which only reads what a page is rendered from. They can't be rolled back, and
    /// have nothing to mask: [#masking] given before is refused by `build`. The content parser parses the response in
    /// the session, with the request as it was sent.
    NotStoredBuildStep<RQ> notStored();

    <RRQ> RollbackOnUnknownOutboxStep<RQ, RRQ> rollbackOnAcceptedOutbox(AtLeastOnce<HttpRequest<RRQ>> rollbackOnAcceptedOutbox);

    <RRQ> BuildStep<RQ, HttpRequest<RRQ>> rollbackOnUnknownOutbox(AtLeastOnce<HttpRequest<RRQ>> rollbackOnUnknownOutbox);

  }

  /// Optional: the rollback on unknown entity type defaults to none.
  public interface RollbackOnUnknownOutboxStep<RQ, RRQ> extends BuildStep<RQ, HttpRequest<RRQ>> {

    BuildStep<RQ, HttpRequest<RRQ>> rollbackOnUnknownOutbox(AtLeastOnce<HttpRequest<RRQ>> rollbackOnUnknownOutbox);

  }

  public interface BuildStep<RQ, RM> {

    AtMostOnce<HttpRequest<RQ>, RM> build(String name, UUID id);
  }

  public interface NotStoredBuildStep<RQ> {

    /// @throws IllegalArgumentException if masking was given, as nothing is stored to mask
    AtMostOnce.NotStored<HttpRequest<RQ>> build(String name, UUID id);
  }

  private static final class WithNothing implements RequestPayloadTypeStep {

    @Override
    public <RQ> ResponsePayloadTypeStep<RQ> requestPayloadType(DataType<RQ> requestPayloadType) {
      return new WithRequestPayloadType<>(requestPayloadType);
    }
  }

  private static final class WithRequestPayloadType<RQ> implements ResponsePayloadTypeStep<RQ> {

    private final DataType<RQ> requestPayloadType;

    private WithRequestPayloadType(DataType<RQ> requestPayloadType) {
      this.requestPayloadType = requestPayloadType;
    }

    @Override
    public <RS> ForwarderStep<RQ, RS> responsePayloadType(DataType<RS> responsePayloadType) {
      return new WithPayloadTypes<>(requestPayloadType, responsePayloadType);
    }
  }

  private static final class WithPayloadTypes<RQ, RS> implements ForwarderStep<RQ, RS>,
      InflightTimeoutStep<RQ, RS> {

    private final DataType<RQ> requestPayloadType;
    private final DataType<RS> responsePayloadType;
    private HttpClient forwarder;
    private Duration inflightTimeout = Duration.ofSeconds(10);
    private EntityType processType;
    private Callback<EntityType, ?> onNotSent = new Callback<>(RequestNotSent, _ -> null);
    private Callback<EntityType, ?> onMissingResponse = new Callback<>(TimeoutExpired, _ -> null);
    private Callback<Tuple2<HttpResponse<byte[]>, String>, ?> onInvalidResponseRejection = new Callback<>(InvalidReplyReceived, Tuple2::t2);
    private Callback<Tuple2<HttpResponse<byte[]>, String>, ?> onInvalidResponseUnknown = new Callback<>(InvalidReplyReceived, Tuple2::t2);

    private WithPayloadTypes(
        DataType<RQ> requestPayloadType,
        DataType<RS> responsePayloadType
    ) {
      this.requestPayloadType = requestPayloadType;
      this.responsePayloadType = responsePayloadType;
    }

    @Override
    public InflightTimeoutStep<RQ, RS> forwarder(HttpClient forwarder) {
      this.forwarder = forwarder;
      return this;
    }

    @Override
    public ProcessTypeStep<RQ, RS> inflightTimeout(Duration inflightTimeout) {
      this.inflightTimeout = inflightTimeout;
      return this;
    }

    @Override
    public OnNotSentStep<RQ, RS> processType(EntityType processType) {
      this.processType = processType;
      return this;
    }

    @Override
    public <S> OnMissingResponseStep<RQ, RS> onNotSent(
        EventType<S, ?> eventType,
        Function<EntityType, S> dataAdapter
    ) {
      this.onNotSent = new Callback<>(eventType, dataAdapter);
      return this;
    }

    @Override
    public OnMissingResponseStep<RQ, RS> onNotSent(EventType<Void, ?> eventType) {
      this.onNotSent = new Callback<>(eventType, _ -> null);
      return this;
    }

    @Override
    public <S> OnInvalidResponseRejectionStep<RQ, RS> onMissingResponse(
        EventType<S, ?> eventType,
        Function<EntityType, S> dataAdapter
    ) {
      this.onMissingResponse = new Callback<>(eventType, dataAdapter);
      return this;
    }

    @Override
    public OnInvalidResponseRejectionStep<RQ, RS> onMissingResponse(EventType<Void, ?> eventType) {
      this.onMissingResponse = new Callback<>(eventType, _ -> null);
      return this;
    }

    @Override
    public <S> OnInvalidResponseUnknownStep<RQ, RS> onInvalidResponseRejection(
        EventType<S, ?> eventType,
        Function<Tuple2<HttpResponse<byte[]>, String>, S> dataAdapter
    ) {
      this.onInvalidResponseRejection = new Callback<>(eventType, dataAdapter);
      return this;
    }

    @Override
    public OnInvalidResponseUnknownStep<RQ, RS> onInvalidResponseRejection(EventType<Void, ?> eventType) {
      return onInvalidResponseRejection(eventType, _ -> null);
    }

    @Override
    public <S> ContentParserStep<RQ, RS> onInvalidResponseUnknown(
        EventType<S, ?> eventType,
        Function<Tuple2<HttpResponse<byte[]>, String>, S> dataAdapter
    ) {
      this.onInvalidResponseUnknown = new Callback<>(eventType, dataAdapter);
      return this;
    }

    @Override
    public ContentParserStep<RQ, RS> onInvalidResponseUnknown(EventType<Void, ?> eventType) {
      return onInvalidResponseUnknown(eventType, _ -> null);
    }

    @Override
    public OnSuccessStep<RQ, RS> contentParser(Function<HttpResponse<byte[]>, Validated<RS>> contentParser) {
      return new WithContentParser<>(
          requestPayloadType,
          responsePayloadType,
          forwarder,
          inflightTimeout,
          processType,
          onNotSent,
          onMissingResponse,
          onInvalidResponseRejection,
          onInvalidResponseUnknown,
          contentParser,
          null
      );
    }

    @Override
    public OnSuccessStep<RQ, RS> contentParser(
        BiFunction<HttpRequest<RQ>, HttpResponse<byte[]>, Validated<RS>> contentParser
    ) {
      return new WithContentParser<>(
          requestPayloadType,
          responsePayloadType,
          forwarder,
          inflightTimeout,
          processType,
          onNotSent,
          onMissingResponse,
          onInvalidResponseRejection,
          onInvalidResponseUnknown,
          null,
          contentParser
      );
    }
  }

  private static final class WithContentParser<RQ, RS> implements OnSuccessStep<RQ, RS>,
      OnFailureStep<RQ, RS>, OnValidResponseUnknownStep<RQ, RS>, IsAcceptedStep<RQ, RS>,
      IsRejectedStep<RQ, RS>, IsRejectedByInvalidResponseStep<RQ, RS>, RollbackOnAcceptedOutboxStep<RQ> {

    private final DataType<RQ> requestPayloadType;
    private final DataType<RS> responsePayloadType;
    private final HttpClient forwarder;
    private final Duration inflightTimeout;
    private final EntityType processType;
    private final Callback<EntityType, ?> onNotSent;
    private final Callback<EntityType, ?> onMissingResponse;
    private final Callback<Tuple2<HttpResponse<byte[]>, String>, ?> onInvalidResponseRejection;
    private final Callback<Tuple2<HttpResponse<byte[]>, String>, ?> onInvalidResponseUnknown;
    private final Function<HttpResponse<byte[]>, Validated<RS>> contentParser;
    private final BiFunction<HttpRequest<RQ>, HttpResponse<byte[]>, Validated<RS>> requestAwareContentParser;
    private Callback<HttpResponse<RS>, ?> onSuccess;
    private Callback<HttpResponse<RS>, ?> onFailure;
    private Callback<HttpResponse<RS>, ?> onValidResponseUnknown;
    private Predicate<HttpResponse<RS>> isAccepted;
    private Predicate<HttpResponse<RS>> isRejected;
    private Predicate<Tuple2<HttpResponse<byte[]>, String>> isRejectedByInvalidResponse;
    private Masking masking = Masking.NONE;
    private boolean masked;

    private WithContentParser(
        DataType<RQ> requestPayloadType,
        DataType<RS> responsePayloadType,
        HttpClient forwarder,
        Duration inflightTimeout,
        EntityType processType,
        Callback<EntityType, ?> onNotSent,
        Callback<EntityType, ?> onMissingResponse,
        Callback<Tuple2<HttpResponse<byte[]>, String>, ?> onInvalidResponseRejection,
        Callback<Tuple2<HttpResponse<byte[]>, String>, ?> onInvalidResponseUnknown,
        Function<HttpResponse<byte[]>, Validated<RS>> contentParser,
        BiFunction<HttpRequest<RQ>, HttpResponse<byte[]>, Validated<RS>> requestAwareContentParser
    ) {
      this.requestPayloadType = requestPayloadType;
      this.responsePayloadType = responsePayloadType;
      this.forwarder = forwarder;
      this.inflightTimeout = inflightTimeout;
      this.processType = processType;
      this.onNotSent = onNotSent;
      this.onMissingResponse = onMissingResponse;
      this.onInvalidResponseRejection = onInvalidResponseRejection;
      this.onInvalidResponseUnknown = onInvalidResponseUnknown;
      this.contentParser = contentParser;
      this.requestAwareContentParser = requestAwareContentParser;
    }

    @Override
    public <S> OnFailureStep<RQ, RS> onSuccess(
        EventType<S, ?> eventType,
        Function<HttpResponse<RS>, S> dataAdapter
    ) {
      this.onSuccess = new Callback<>(eventType, dataAdapter);
      return this;
    }

    @Override
    public OnFailureStep<RQ, RS> onSuccess(EventType<Void, ?> eventType) {
      return onSuccess(eventType, _ -> null);
    }

    @Override
    public <S> OnValidResponseUnknownStep<RQ, RS> onFailure(
        EventType<S, ?> eventType,
        Function<HttpResponse<RS>, S> dataAdapter
    ) {
      this.onFailure = new Callback<>(eventType, dataAdapter);
      return this;
    }

    @Override
    public OnValidResponseUnknownStep<RQ, RS> onFailure(EventType<Void, ?> eventType) {
      return onFailure(eventType, _ -> null);
    }

    @Override
    public <S> IsAcceptedStep<RQ, RS> onValidResponseUnknown(
        EventType<S, ?> eventType,
        Function<HttpResponse<RS>, S> dataAdapter
    ) {
      this.onValidResponseUnknown = new Callback<>(eventType, dataAdapter);
      return this;
    }

    @Override
    public IsAcceptedStep<RQ, RS> onValidResponseUnknown(EventType<Void, ?> eventType) {
      return onValidResponseUnknown(eventType, _ -> null);
    }

    @Override
    public IsRejectedStep<RQ, RS> isAccepted(Predicate<HttpResponse<RS>> isAccepted) {
      this.isAccepted = isAccepted;
      return this;
    }

    @Override
    public IsRejectedByInvalidResponseStep<RQ, RS> isRejected(Predicate<HttpResponse<RS>> isRejected) {
      this.isRejected = isRejected;
      return this;
    }

    @Override
    public RollbackOnAcceptedOutboxStep<RQ> isRejectedByInvalidResponse(
        Predicate<Tuple2<HttpResponse<byte[]>, String>> isRejectedByInvalidResponse
    ) {
      this.isRejectedByInvalidResponse = isRejectedByInvalidResponse;
      return this;
    }

    private <RM> BuildStep<RQ, RM> buildStep(
        AtLeastOnce<RM> rollbackOnAcceptedOutbox,
        AtLeastOnce<RM> rollbackOnUnknownOutbox
    ) {
      Masking stored = Masking.CREDENTIALS.and(masking);
      var builder = builder()
          .masking(
              request -> HttpReplies.maskedRequest(stored, requestPayloadType, request),
              stored::mask,
              response -> HttpReplies.maskedResponse(stored, responsePayloadType, response)
          );
      return (name, id) -> builder.build(name, id, rollbackOnAcceptedOutbox, rollbackOnUnknownOutbox);
    }

    /// The builder of the transport-outbox with the settings given, but no masking
    private AtMostOnceBuilder<HttpRequest<RQ>, HttpResponse<byte[]>, HttpResponse<RS>> builder() {
      return AtMostOnceBuilder.of(
              new HttpTransport<>(forwarder, requestPayloadType),
              HttpDataType.forRequest(requestPayloadType),
              HttpDataType.forResponse(),
              HttpDataType.forResponse(responsePayloadType)
          )
          .inflightTimeout(inflightTimeout)
          .processType(processType)
          .onNotSent(onNotSent)
          .onNoReply(onMissingResponse)
          .onInvalidReplyRejection(onInvalidResponseRejection)
          .onInvalidReplyUnknown(onInvalidResponseUnknown)
          .onSuccess(onSuccess)
          .onFailure(onFailure)
          .onValidReplyUnknown(onValidResponseUnknown)
          .replyParser(HttpReplies.replyParser(contentParser, requestAwareContentParser))
          .isAccepted(isAccepted)
          .isRejected(isRejected)
          .isRejectedByInvalidReply(isRejectedByInvalidResponse);
    }

    @Override
    public NotStoredBuildStep<RQ> notStored() {
      return (name, id) -> {
        if (masked)
          throw new IllegalArgumentException(
              "The outbox request " + name + " isn't stored, so it has nothing to mask. Leave out masking."
          );
        return builder().notStored().build(name, id);
      };
    }

    @Override
    public RollbackOnAcceptedOutboxStep<RQ> masking(Masking masking) {
      this.masking = this.masking.and(Objects.requireNonNull(masking));
      this.masked = true;
      return this;
    }

    @Override
    public <RRQ> RollbackOnUnknownOutboxStep<RQ, RRQ> rollbackOnAcceptedOutbox(AtLeastOnce<HttpRequest<RRQ>> rollbackOnAcceptedOutbox) {
      return new RollbackOnUnknownOutboxStep<>() {
        @Override
        public BuildStep<RQ, HttpRequest<RRQ>> rollbackOnUnknownOutbox(AtLeastOnce<HttpRequest<RRQ>> rollbackOnUnknownOutbox) {
          return buildStep(rollbackOnAcceptedOutbox, rollbackOnUnknownOutbox);
        }

        @Override
        public AtMostOnce<HttpRequest<RQ>, HttpRequest<RRQ>> build(String name, UUID id) {
          return buildStep(rollbackOnAcceptedOutbox, null).build(name, id);
        }
      };
    }

    @Override
    public <RRQ> BuildStep<RQ, HttpRequest<RRQ>> rollbackOnUnknownOutbox(AtLeastOnce<HttpRequest<RRQ>> rollbackOnUnknownOutbox) {
      return buildStep(null, rollbackOnUnknownOutbox);
    }

    @Override
    public AtMostOnce<HttpRequest<RQ>, Void> build(String name, UUID id) {
      return this.<Void>buildStep(null, null).build(name, id);
    }
  }

}
