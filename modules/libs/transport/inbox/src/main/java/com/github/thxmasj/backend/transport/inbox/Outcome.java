package com.github.thxmasj.backend.transport.inbox;

import static java.util.Objects.requireNonNull;

/// What the inbox did with a received message: accepted, rejected or failed. It is stored with the message, and a
/// repeated message gets the same outcome, so the transport acknowledges a message with any outcome, and receives it
/// again only when it has none, e.g. as its transaction failed and nothing was stored. It is the reply of a transport with no replies to send (see
/// [OutcomeReplies]). A transport that answers a message, e.g. HTTP, replies with its own response instead.
///
/// @param reason why the message was rejected or failed, or null if it was accepted
public record Outcome(Status status, String reason) {

  public enum Status {
    Accepted,
    Rejected,
    Failed
  }

  public Outcome {
    requireNonNull(status, "status");
    if (status == Status.Accepted && reason != null)
      throw new IllegalArgumentException("An accepted message has no reason");
    if (status != Status.Accepted)
      requireNonNull(reason, "reason");
  }

  public static Outcome accepted() {
    return new Outcome(Status.Accepted, null);
  }

  public static Outcome rejected(String reason) {
    return new Outcome(Status.Rejected, reason);
  }

  public static Outcome failed(String reason) {
    return new Outcome(Status.Failed, reason);
  }
}
