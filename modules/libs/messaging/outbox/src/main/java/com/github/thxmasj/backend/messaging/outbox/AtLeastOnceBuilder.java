package com.github.thxmasj.backend.messaging.outbox;

import static java.util.Objects.requireNonNull;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.TransitionModelBuilder.TransitionContext;
import com.github.thxmasj.backend.core.Tuples.Tuple2;
import com.github.thxmasj.backend.core.Validated;
import com.github.thxmasj.backend.messaging.outbox.AtLeastOnce.RetryContext;
import java.time.Duration;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;

/// Builder of [AtLeastOnce] outboxes sending messages of type `M` with a [Transport] giving replies of type `W`, which
/// the reply parser makes valid replies of type `V` of, or tells why they aren't. A transport gives its users a builder
/// of its own, in its own concepts, which builds the outbox with this one, e.g. the HTTP outbox's, which tells a reply
/// by its status code.
///
/// The settings without a default must be given before [#build]: [#replyParser], [#isAccepted],
/// [#isFailureTransient], [#isRejectedByInvalidReply], [#isFailureByInvalidReplyTransient], [#isAttemptAvailable] and
/// [#backoffAlgorithm].
public final class AtLeastOnceBuilder<M, W, V> {

  private final Transport<M, W> transport;
  private final DataType<M> messageType;
  private final DataType<W> replyType;
  private final DataType<V> validReplyType;
  private BiFunction<TransitionContext<Void>, M, M> repeatMessageCreator = (_, message) -> message;
  private Duration inflightTimeout = Duration.ofSeconds(10);
  private EntityType processType;
  private Callback<V, ?> onSuccess;
  private BiFunction<M, W, Validated<V>> replyParser;
  private Predicate<V> isAccepted;
  private Predicate<V> isFailureTransient;
  private Predicate<Tuple2<W, String>> isRejectedByInvalidReply;
  private Predicate<Tuple2<W, String>> isFailureByInvalidReplyTransient;
  private Predicate<RetryContext> isAttemptAvailable;
  private Function<RetryContext, Duration> backoffAlgorithm;

  private AtLeastOnceBuilder(
      Transport<M, W> transport,
      DataType<M> messageType,
      DataType<W> replyType,
      DataType<V> validReplyType
  ) {
    this.transport = requireNonNull(transport, "transport");
    this.messageType = requireNonNull(messageType, "messageType");
    this.replyType = requireNonNull(replyType, "replyType");
    this.validReplyType = requireNonNull(validReplyType, "validReplyType");
  }

  /// A builder of outboxes sending with the transport
  ///
  /// @param messageType    the data type of the messages, as they are stored
  /// @param replyType      the data type of the replies of the transport, as they are stored when they aren't valid
  /// @param validReplyType the data type of the valid replies, as they are stored
  public static <M, W, V> AtLeastOnceBuilder<M, W, V> of(
      Transport<M, W> transport,
      DataType<M> messageType,
      DataType<W> replyType,
      DataType<V> validReplyType
  ) {
    return new AtLeastOnceBuilder<>(transport, messageType, replyType, validReplyType);
  }

  /// Makes the message of a redispatch, a retry or an accepted or dead request sent again, of the message of the
  /// original attempt, which it defaults to. It is given the context of the redispatch, whose log has the events of
  /// all attempts, including an acceptance if the request has been accepted.
  public AtLeastOnceBuilder<M, W, V> repeatMessageCreator(BiFunction<TransitionContext<Void>, M, M> repeatMessageCreator) {
    this.repeatMessageCreator = requireNonNull(repeatMessageCreator);
    return this;
  }

  /// How long a reply is waited for, ten seconds by default
  public AtLeastOnceBuilder<M, W, V> inflightTimeout(Duration inflightTimeout) {
    this.inflightTimeout = requireNonNull(inflightTimeout);
    return this;
  }

  /// The entity type of the processes dispatching the requests, which the callback is triggered on. None by default,
  /// which is sufficient as long as no callback is given.
  public AtLeastOnceBuilder<M, W, V> processType(EntityType processType) {
    this.processType = processType;
    return this;
  }

  /// The event triggered on the process when the request is accepted, the first time. None by default.
  public AtLeastOnceBuilder<M, W, V> onSuccess(Callback<V, ?> onSuccess) {
    this.onSuccess = onSuccess;
    return this;
  }

  /// Makes a valid reply of a reply to the message, or tells why it isn't valid
  public AtLeastOnceBuilder<M, W, V> replyParser(BiFunction<M, W, Validated<V>> replyParser) {
    this.replyParser = requireNonNull(replyParser);
    return this;
  }

  /// Whether a valid reply accepts the message. If it doesn't, it rejects it.
  public AtLeastOnceBuilder<M, W, V> isAccepted(Predicate<V> isAccepted) {
    this.isAccepted = requireNonNull(isAccepted);
    return this;
  }

  /// Whether a valid reply rejecting the message rejects it transiently, so that it is sent again, or else permanently
  public AtLeastOnceBuilder<M, W, V> isFailureTransient(Predicate<V> isFailureTransient) {
    this.isFailureTransient = requireNonNull(isFailureTransient);
    return this;
  }

  /// Whether a reply which isn't valid, with why it isn't, rejects the message. If it doesn't, the outcome is unknown,
  /// and the message is sent again.
  public AtLeastOnceBuilder<M, W, V> isRejectedByInvalidReply(Predicate<Tuple2<W, String>> isRejectedByInvalidReply) {
    this.isRejectedByInvalidReply = requireNonNull(isRejectedByInvalidReply);
    return this;
  }

  /// Whether a reply which isn't valid and rejects the message rejects it transiently, so that it is sent again, or
  /// else permanently
  public AtLeastOnceBuilder<M, W, V> isFailureByInvalidReplyTransient(
      Predicate<Tuple2<W, String>> isFailureByInvalidReplyTransient
  ) {
    this.isFailureByInvalidReplyTransient = requireNonNull(isFailureByInvalidReplyTransient);
    return this;
  }

  /// Whether the message is sent again, or given up
  public AtLeastOnceBuilder<M, W, V> isAttemptAvailable(Predicate<RetryContext> isAttemptAvailable) {
    this.isAttemptAvailable = requireNonNull(isAttemptAvailable);
    return this;
  }

  /// How long to wait before the message is sent again
  public AtLeastOnceBuilder<M, W, V> backoffAlgorithm(Function<RetryContext, Duration> backoffAlgorithm) {
    this.backoffAlgorithm = requireNonNull(backoffAlgorithm);
    return this;
  }

  /// @throws NullPointerException if a setting without a default wasn't given
  public AtLeastOnce<M> build(String name, UUID id) {
    return new AtLeastOnce<>(
        requireNonNull(name, "name"),
        requireNonNull(id, "id"),
        new AtLeastOnce.Shape<>(
            messageType,
            replyType,
            validReplyType,
            repeatMessageCreator,
            new SendAction<>(transport, replyType, inflightTimeout),
            processType,
            onSuccess,
            requireNonNull(replyParser, "replyParser"),
            requireNonNull(isAccepted, "isAccepted"),
            requireNonNull(isFailureTransient, "isFailureTransient"),
            requireNonNull(isRejectedByInvalidReply, "isRejectedByInvalidReply"),
            requireNonNull(isFailureByInvalidReplyTransient, "isFailureByInvalidReplyTransient"),
            requireNonNull(isAttemptAvailable, "isAttemptAvailable"),
            requireNonNull(backoffAlgorithm, "backoffAlgorithm")
        )
    );
  }

}
