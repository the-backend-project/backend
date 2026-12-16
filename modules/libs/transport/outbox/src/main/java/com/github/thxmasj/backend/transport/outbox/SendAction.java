package com.github.thxmasj.backend.transport.outbox;

import static com.github.thxmasj.backend.transport.outbox.EventTypes.NotSentInTime;
import static com.github.thxmasj.backend.transport.outbox.EventTypes.SendFailed;
import static com.github.thxmasj.backend.transport.outbox.EventTypes.SendNotScheduled;
import static com.github.thxmasj.backend.transport.outbox.EventTypes.TimeoutExpired;

import com.github.thxmasj.backend.core.Action;
import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.InputEvent;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import reactor.core.publisher.Mono;

/// Sends the message of an outbox request with its [Transport], and gives the outcome, the outbox request's next event:
/// [#replyReceived()] with the reply, or the event type of a failure.
final class SendAction<M, W> implements Action<M> {

  private final Transport<M, W> transport;
  private final Duration inflightTimeout;
  private final EventType<W, Void> replyReceived;

  /// @param replyType       the data type of the replies of the transport
  /// @param inflightTimeout the inflight timeout of the outbox, the timeout of the action
  SendAction(Transport<M, W> transport, DataType<W> replyType, Duration inflightTimeout) {
    this.transport = transport;
    this.inflightTimeout = inflightTimeout;
    this.replyReceived = EventType.of(
        "Reply received",
        UUID.fromString("cd730efa-286d-4e29-b8bf-55df708fe889"),
        replyType,
        DataType.none()
    );
  }

  @Override
  public String name() {return "Send";}

  /// The reply, and the failures before which the message certainly wasn't sent and after which it may have been
  @Override
  public List<EventType<?, ?>> outcomes() {
    return Stream.<EventType<?, ?>>concat(Stream.of(replyReceived), Stream.concat(notSent().stream(), maybeSent().stream()))
        .toList();
  }

  /// The inflight timeout of the outbox. An outbox request moves on by then at the latest: the action gives
  /// `TimeoutExpired` (see [#failed]) if it has no reply then. The delayed `TimeoutExpired` at the same time is the
  /// safety net for an instance which stops before the action has run. Whichever outcome is stored first wins, and
  /// one which comes later is dropped, as the first took its number. A request which isn't stored has no delayed
  /// `TimeoutExpired`, so this is its only timeout.
  @Override
  public Duration timeout() {
    return inflightTimeout;
  }

  Duration inflightTimeout() {
    return inflightTimeout;
  }

  /// The event of a reply of the transport
  EventType<W, Void> replyReceived() {
    return replyReceived;
  }

  /// The event types of the failures before which the message certainly wasn't sent, the outbox's and the transport's
  List<EventType<Void, Void>> notSent() {
    return Stream.concat(Stream.of(NotSentInTime, SendNotScheduled), transport.notSent().stream()).toList();
  }

  /// The event types of the failures after which the message may have been sent, the outbox's and the transport's
  List<EventType<Void, Void>> maybeSent() {
    return Stream.concat(Stream.of(TimeoutExpired, SendFailed), transport.maybeSent().stream()).toList();
  }

  /// The message, made in the transition dispatching it, so that one which can't be sent fails the transition, before
  /// it is stored or sent
  ///
  /// @throws IllegalArgumentException if the transport can't send the message, see [Transport#checked]
  M message(M message) {
    return transport.checked(message);
  }

  @Override
  public Mono<InputEvent<?>> execute(M message, Duration timeLeft) {
    // An exception the transport throws rather than giving a Mono goes to failed, as one in the Mono does: a transport
    // may have sent the message before it throws. The transport may wait for what the message needs, e.g. an access
    // token, until shortly before the action's timeout passes.
    return transport.send(message, timeLeft)
        .<InputEvent<?>>map(reply -> new InputEvent<>(replyReceived, reply))
        .onErrorResume(
            failure -> transport.failure(failure) != null,
            failure -> Mono.just(new InputEvent<>(transport.failure(failure), null))
        );
  }

  /// The outcome of a failure which [#execute] doesn't tell itself:
  ///
  /// - `NotSentInTime` if the action wasn't run ([Action.NotRun]), as the inflight timeout had passed before the
  ///   message could be sent, so it certainly wasn't. It races the delayed `TimeoutExpired` at the same timeout, which
  ///   is due already, so the message may end up as one which timed out.
  /// - `SendNotScheduled` if the action couldn't be started ([Action.NotStarted]), as the scheduler refused it, e.g.
  ///   under load or while the instance shuts down, so the message certainly wasn't sent.
  /// - `TimeoutExpired` for a timeout of the action, as the message may have been sent but no reply came.
  /// - What [Transport#failure] makes of any other failure, e.g. its own timeout, or else `SendFailed`, also for an
  ///   exception the transport throws rather than giving a [Mono], as a transport may have sent the message before it
  ///   throws, so the message may have been handled: the safe side for an outbox which sends it at most once.
  ///
  /// Both outboxes handle the failures of [#notSent()] as a message which wasn't sent, and those of [#maybeSent()] as
  /// one which may have been.
  @Override
  public InputEvent<?> failed(Throwable failure) {
    if (failure instanceof Action.NotRun)
      return new InputEvent<>(NotSentInTime, null);
    if (failure instanceof Action.NotStarted)
      return new InputEvent<>(SendNotScheduled, null);
    if (failure instanceof java.util.concurrent.TimeoutException)
      return new InputEvent<>(TimeoutExpired, null);
    EventType<Void, Void> transportFailure = transport.failure(failure);
    return new InputEvent<>(transportFailure != null ? transportFailure : SendFailed, null);
  }
}
