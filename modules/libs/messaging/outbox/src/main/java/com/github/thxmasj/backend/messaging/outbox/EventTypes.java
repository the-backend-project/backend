package com.github.thxmasj.backend.messaging.outbox;

import static com.github.thxmasj.backend.core.EventType.of;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EventType;
import java.util.UUID;

/// The event types of the outcomes of a send which every outbox has, whatever its [Transport]. A transport adds its own
/// failures, see [Transport#notSent()] and [Transport#maybeSent()].
public interface EventTypes {

  /// The default event of the callback `onNotSent` of an `AtMostOnce` outbox, triggered on the process: the message
  /// certainly wasn't sent, so it wasn't handled. The outbox request's own event tells why: `NotSentInTime`,
  /// `SendNotScheduled` or one of the transport's, e.g. `ConnectionFailed` of HTTP. Only for `onNotSent`: given to
  /// another callback, e.g. `onFailure`, it would tell a message which was sent and refused as one not sent, so an
  /// application which wants an event of its own for another callback defines one.
  EventType<Void, Void> RequestNotSent = of("Request not sent", UUID.fromString("f91e560f-ba7b-4e14-976a-82e592a627f5"));

  /// The default event of the callbacks of an `AtMostOnce` outbox for a reply which isn't valid, triggered on the
  /// process with why it isn't
  EventType<String, String> InvalidReplyReceived =
      of("Invalid reply received", UUID.fromString("450679ab-bc60-46cb-bb97-d171c34c2750"), DataType.string());

  /// No reply came within the inflight timeout of the outbox, so the message may have been sent and handled
  EventType<Void, Void> TimeoutExpired = EventType.of(
      "Timeout expired",
      UUID.fromString("7ff41071-2411-405d-acf2-c3b66823f17d")
  );
  /// The inflight timeout had passed before the message was to be sent, e.g. as the transaction dispatching it took
  /// that long, so it wasn't sent
  EventType<Void, Void> NotSentInTime = EventType.of(
      "Not sent in time",
      UUID.fromString("cd938500-c513-4e8f-9b5c-769f317553d3")
  );
  /// Sending the message couldn't be scheduled, before the inflight timeout passed, as the scheduler to run it on
  /// refused it, e.g. as the instance is overloaded or shutting down, so it wasn't sent
  EventType<Void, Void> SendNotScheduled = EventType.of(
      "Send not scheduled",
      UUID.fromString("a237f7e0-105e-4436-8622-66ffb4d7b6d7")
  );
  /// The send failed otherwise than by a failure the transport tells apart or a timeout, e.g. as the transport threw an
  /// exception, so the message may have been sent and handled
  EventType<Void, Void> SendFailed = EventType.of(
      "Send failed",
      UUID.fromString("d55fb94a-c422-4d5a-a329-da1c897fa3e4")
  );

}
