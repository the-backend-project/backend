package com.github.thxmasj.backend.transport.inbox;

import com.github.thxmasj.backend.core.EventReference;
import java.time.ZonedDateTime;

/// Creates the replies of the requests of an inbox, of type `R`, which the inbox stores and gives the routing, e.g. HTTP
/// responses with the status code of each kind of reply. A transport without replies to send, e.g. a message broker,
/// still creates them, to record what became of each request, as [Outcome]s with [OutcomeReplies].
///
/// @param <R> the reply
/// @param <F> the refusal of an unauthorized request
public interface Replies<R, F> {

  /// What became of a request, which its reply tells
  enum Kind {
    /// The application accepted the request, or rolled it back
    Accepted,
    /// The request is invalid, e.g. its body, message id or entity, or conflicts with an earlier one
    Invalid,
    /// The application rejected the request, or the rollback of it
    Rejected,
    /// The application failed to process the request
    Failed,
    /// The request repeats an earlier one, whose reply can't be repeated as it is masked. It has no detail: the
    /// transport says it in its own terms.
    Unrepeatable
  }

  /// The reply of the kind
  ///
  /// @param detail what became of the request, e.g. the reason it is invalid, or null for [Kind#Unrepeatable]
  /// @param reference the event the request caused on the application, or null if it caused none
  R reply(Kind kind, String detail, EventReference reference, String correlationId, ZonedDateTime timestamp);

  /// The reply of a request refused by the authorizer of its inbox request
  R refused(F refusal, String correlationId, ZonedDateTime timestamp);
}
