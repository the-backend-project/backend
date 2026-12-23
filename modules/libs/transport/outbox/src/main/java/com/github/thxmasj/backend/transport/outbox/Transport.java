package com.github.thxmasj.backend.transport.outbox;

import com.github.thxmasj.backend.core.EventType;
import java.time.Duration;
import java.util.List;
import reactor.core.publisher.Mono;

/// Sends the messages of an outbox, of type `M`, and gives their replies, of type `W`, e.g. an HTTP client giving the
/// response to a request, or a producer of a message broker giving the broker's acknowledgement of a record. The outbox
/// tells from the reply whether the message was accepted or rejected, with the predicates it is built with, so a
/// transport whose refusals aren't failures, e.g. a broker refusing a record as too large, gives them as replies too.
///
/// A send which gives no reply fails. The outbox tells by the failure whether the message may have been sent:
///
/// - certainly not, if the send wasn't run in time or couldn't be started, or if [#failure] gives one of the event
///   types of [#notSent()], e.g. as no connection could be made;
/// - maybe, if it timed out, or if [#failure] gives one of the event types of [#maybeSent()], or none, e.g. as the
///   connection dropped after the message was written.
///
/// An outbox sending at least once sends the message again in either case, while one sending at most once gives up.
public interface Transport<M, W> {

  /// Sends the message and gives its reply
  ///
  /// @param maxWait how long the transport may wait for what the message needs before it is sent, e.g. an access
  ///                token, which a transport waiting for nothing ignores
  Mono<W> send(M message, Duration maxWait);

  /// The message, checked to be one the transport can send, in the transition dispatching it, so that one which can't
  /// be sent fails the transition, before it is stored or sent
  ///
  /// @throws IllegalArgumentException if the message can't be sent, e.g. as it has a header the transport adds itself
  ///                                  or a payload it can't marshal
  default M checked(M message) {
    return message;
  }

  /// The event types of the transport's failures before which the message certainly wasn't sent, besides the outbox's
  /// own, `NotSentInTime` and `SendNotScheduled`
  default List<EventType<Void, Void>> notSent() {
    return List.of();
  }

  /// The event types of the transport's failures after which the message may have been sent, besides the outbox's own,
  /// `TimeoutExpired` and `SendFailed`
  default List<EventType<Void, Void>> maybeSent() {
    return List.of();
  }

  /// The event type of a failure of [#send], one of [#notSent()] or [#maybeSent()], or [EventTypes#TimeoutExpired] for
  /// a timeout of the transport's own, or null for one the transport doesn't tell apart, which the outbox takes as
  /// [EventTypes#SendFailed]: a message which may have been sent
  default EventType<Void, Void> failure(Throwable failure) {
    return null;
  }

}
