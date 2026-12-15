package com.github.thxmasj.backend.transport.outbox;

import static com.github.thxmasj.backend.transport.outbox.EventTypes.InvalidReplyReceived;
import static com.github.thxmasj.backend.transport.outbox.EventTypes.RequestNotSent;
import static com.github.thxmasj.backend.transport.outbox.EventTypes.TimeoutExpired;
import static java.util.Objects.requireNonNull;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.Tuples.Tuple2;
import com.github.thxmasj.backend.core.Validated;
import java.time.Duration;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/// Builder of [AtMostOnce] outboxes sending messages of type `M` with a [Transport] giving replies of type `W`, which
/// the reply parser makes valid replies of type `V` of, or tells why they aren't. A transport gives its users a builder
/// of its own, in its own concepts, which builds the outbox with this one, e.g. the HTTP outbox's, which tells a reply
/// by its status code.
///
/// The settings without a default must be given before [#build]: [#replyParser], [#isAccepted], [#isRejected] and
/// [#isRejectedByInvalidReply].
public final class AtMostOnceBuilder<M, W, V> {

  private final Transport<M, W> transport;
  private final DataType<M> messageType;
  private final DataType<W> replyType;
  private final DataType<V> validReplyType;
  private Duration inflightTimeout = Duration.ofSeconds(10);
  private EntityType processType;
  private Callback<EntityType, ?> onNotSent = new Callback<>(RequestNotSent, _ -> null);
  private Callback<EntityType, ?> onNoReply = new Callback<>(TimeoutExpired, _ -> null);
  private Callback<Tuple2<W, String>, ?> onInvalidReplyRejection = new Callback<>(InvalidReplyReceived, Tuple2::t2);
  private Callback<Tuple2<W, String>, ?> onInvalidReplyUnknown = new Callback<>(InvalidReplyReceived, Tuple2::t2);
  private Callback<V, ?> onSuccess;
  private Callback<V, ?> onFailure;
  private Callback<V, ?> onValidReplyUnknown;
  private BiFunction<M, W, Validated<V>> replyParser;
  private Predicate<V> isAccepted;
  private Predicate<V> isRejected;
  private Predicate<Tuple2<W, String>> isRejectedByInvalidReply;
  private AtMostOnce.Masking<M, W, V> masking = AtMostOnce.Masking.none();
  private boolean masked;

  private AtMostOnceBuilder(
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
  public static <M, W, V> AtMostOnceBuilder<M, W, V> of(
      Transport<M, W> transport,
      DataType<M> messageType,
      DataType<W> replyType,
      DataType<V> validReplyType
  ) {
    return new AtMostOnceBuilder<>(transport, messageType, replyType, validReplyType);
  }

  /// How long a reply is waited for, ten seconds by default
  public AtMostOnceBuilder<M, W, V> inflightTimeout(Duration inflightTimeout) {
    this.inflightTimeout = requireNonNull(inflightTimeout);
    return this;
  }

  /// The entity type of the processes dispatching the requests, which the callbacks are triggered on. None by default,
  /// which is sufficient as long as no callback is given.
  public AtMostOnceBuilder<M, W, V> processType(EntityType processType) {
    this.processType = processType;
    return this;
  }

  /// The event triggered on the process when the message certainly wasn't sent, [EventTypes#RequestNotSent] by
  /// default, given the entity type of the outbox request
  public AtMostOnceBuilder<M, W, V> onNotSent(Callback<EntityType, ?> onNotSent) {
    this.onNotSent = onNotSent;
    return this;
  }

  /// The event triggered on the process when the message may have been sent but no reply came, e.g. as it timed out,
  /// [EventTypes#TimeoutExpired] by default, given the entity type of the outbox request
  public AtMostOnceBuilder<M, W, V> onNoReply(Callback<EntityType, ?> onNoReply) {
    this.onNoReply = onNoReply;
    return this;
  }

  /// The event triggered on the process when a reply which isn't valid rejects the message,
  /// [EventTypes#InvalidReplyReceived] with why it isn't valid by default
  public AtMostOnceBuilder<M, W, V> onInvalidReplyRejection(Callback<Tuple2<W, String>, ?> onInvalidReplyRejection) {
    this.onInvalidReplyRejection = onInvalidReplyRejection;
    return this;
  }

  /// The event triggered on the process when a reply isn't valid and doesn't tell whether the message was accepted,
  /// [EventTypes#InvalidReplyReceived] with why it isn't valid by default
  public AtMostOnceBuilder<M, W, V> onInvalidReplyUnknown(Callback<Tuple2<W, String>, ?> onInvalidReplyUnknown) {
    this.onInvalidReplyUnknown = onInvalidReplyUnknown;
    return this;
  }

  /// The event triggered on the process when a valid reply accepts the message. None by default.
  public AtMostOnceBuilder<M, W, V> onSuccess(Callback<V, ?> onSuccess) {
    this.onSuccess = onSuccess;
    return this;
  }

  /// The event triggered on the process when a valid reply rejects the message. None by default.
  public AtMostOnceBuilder<M, W, V> onFailure(Callback<V, ?> onFailure) {
    this.onFailure = onFailure;
    return this;
  }

  /// The event triggered on the process when a valid reply neither accepts nor rejects the message. None by default.
  public AtMostOnceBuilder<M, W, V> onValidReplyUnknown(Callback<V, ?> onValidReplyUnknown) {
    this.onValidReplyUnknown = onValidReplyUnknown;
    return this;
  }

  /// Makes a valid reply of a reply to the message, or tells why it isn't valid. The message is read from the event
  /// log, masked as [#masking] makes it, or, for a request which isn't stored, from the session, as it was sent.
  public AtMostOnceBuilder<M, W, V> replyParser(BiFunction<M, W, Validated<V>> replyParser) {
    this.replyParser = requireNonNull(replyParser);
    return this;
  }

  /// Whether a valid reply accepts the message
  public AtMostOnceBuilder<M, W, V> isAccepted(Predicate<V> isAccepted) {
    this.isAccepted = requireNonNull(isAccepted);
    return this;
  }

  /// Whether a valid reply which doesn't accept the message rejects it. If it doesn't, the outcome is unknown.
  public AtMostOnceBuilder<M, W, V> isRejected(Predicate<V> isRejected) {
    this.isRejected = requireNonNull(isRejected);
    return this;
  }

  /// Whether a reply which isn't valid, with why it isn't, rejects the message. If it doesn't, the outcome is unknown.
  public AtMostOnceBuilder<M, W, V> isRejectedByInvalidReply(Predicate<Tuple2<W, String>> isRejectedByInvalidReply) {
    this.isRejectedByInvalidReply = requireNonNull(isRejectedByInvalidReply);
    return this;
  }

  /// What is stored of the message, a reply which isn't valid and a valid reply in the event log, e.g. without
  /// credentials. They are sent and handled as they are: only the events stored are masked. Nothing is masked by
  /// default.
  public AtMostOnceBuilder<M, W, V> masking(
      UnaryOperator<M> message,
      UnaryOperator<W> reply,
      UnaryOperator<V> validReply
  ) {
    this.masking = new AtMostOnce.Masking<>(requireNonNull(message), requireNonNull(reply), requireNonNull(validReply));
    this.masked = true;
    return this;
  }

  /// A builder of outbox requests which aren't stored, see [AtMostOnce.NotStored], with the settings given so far.
  /// Requests which aren't stored suit those which only read, e.g. what a page is rendered from: neither the request
  /// nor its reply is written to the event log.
  public NotStoredBuilder<M, W, V> notStored() {
    return new NotStoredBuilder<>(this);
  }

  /// Builds outbox requests which aren't stored, see [AtMostOnceBuilder#notStored()]. They can't be rolled back, as a
  /// rollback finds the request it rolls back in the event log, so there are no rollback outboxes to give.
  public static final class NotStoredBuilder<M, W, V> {

    private final AtMostOnceBuilder<M, W, V> builder;

    private NotStoredBuilder(AtMostOnceBuilder<M, W, V> builder) {
      this.builder = builder;
    }

    /// An outbox request which isn't stored
    ///
    /// @throws NullPointerException     if a setting without a default wasn't given
    /// @throws IllegalArgumentException if [AtMostOnceBuilder#masking] was given, as nothing is stored to mask
    public AtMostOnce.NotStored<M> build(String name, UUID id) {
      if (builder.masked)
        throw new IllegalArgumentException(
            "The outbox request " + name + " isn't stored, so it has nothing to mask. Leave out masking."
        );
      return new AtMostOnce.NotStored<>(requireNonNull(name, "name"), requireNonNull(id, "id"), builder.shape());
    }
  }

  /// An outbox request which can't be rolled back
  ///
  /// @throws NullPointerException if a setting without a default wasn't given
  public AtMostOnce<M, Void> build(String name, UUID id) {
    return build(name, id, null, null);
  }

  /// An outbox request which is rolled back by the rollback outboxes, either of which may be null for none
  ///
  /// @param rollbackOnAcceptedOutbox the outbox of the rollback of a request which was accepted
  /// @param rollbackOnUnknownOutbox  the outbox of the rollback of a request whose outcome is unknown
  /// @throws NullPointerException if a setting without a default wasn't given
  public <RM> AtMostOnce<M, RM> build(
      String name,
      UUID id,
      AtLeastOnce<RM> rollbackOnAcceptedOutbox,
      AtLeastOnce<RM> rollbackOnUnknownOutbox
  ) {
    return new AtMostOnce<>(
        requireNonNull(name, "name"),
        requireNonNull(id, "id"),
        shape(),
        _ -> rollbackOnAcceptedOutbox,
        _ -> rollbackOnUnknownOutbox
    );
  }

  private AtMostOnce.Shape<?, ?, ?, ?, ?, ?, ?, M, W, V> shape() {
    var callbacks = new AtMostOnce.Callbacks<>(
        onNotSent,
        onNoReply,
        onSuccess,
        onFailure,
        onValidReplyUnknown,
        onInvalidReplyRejection,
        onInvalidReplyUnknown
    );
    var rules = new AtMostOnce.ReplyRules<>(
        requireNonNull(replyParser, "replyParser"),
        requireNonNull(isAccepted, "isAccepted"),
        requireNonNull(isRejected, "isRejected"),
        requireNonNull(isRejectedByInvalidReply, "isRejectedByInvalidReply")
    );
    return new AtMostOnce.Shape<>(
        messageType,
        new SendAction<>(transport, replyType, inflightTimeout),
        processType,
        callbacks,
        rules,
        masking,
        AtMostOnce.Shape.ShapeEventTypes.of(messageType, replyType, validReplyType)
    );
  }

}
