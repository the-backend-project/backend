package com.github.thxmasj.backend.transport.inbox;

import com.github.thxmasj.backend.core.EntityType;
import java.util.List;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/// What the transitions of an inbox request are made from: the entity type of the request, the messages it takes, how
/// they are checked, dispatched and normalized, the replies of its own, its rollback, and how its requests and replies are
/// masked as stored
///
/// @param entityType the inbox request, which the transitions are of
/// @param matcher whether a message is a request of the inbox request
/// @param checks the checks of a request, with a route for each process
/// @param processes the processes of the requests, in the order of the routes of the checks
/// @param normalizer normalizes a request before a repeated request is compared with the first one
/// @param customReplies the replies of the application's own the request takes
/// @param rollback the rollbacks of the request, or null if it can't be rolled back
/// @param maskMessage masks a request as stored
/// @param maskReply masks a reply as stored
/// @param replyMasked whether something of a reply is masked as stored, so that it can't be repeated
/// @param <M> the message
/// @param <R> the reply
/// @param <F> the refusal
/// @param <T> the parsed body
public record RequestDefinition<M, R, F, T>(
    EntityType entityType,
    Predicate<M> matcher,
    Checks<M, T, F> checks,
    List<InboxProcess<M, T, ?>> processes,
    UnaryOperator<M> normalizer,
    List<CustomReply<?, R>> customReplies,
    InboxRollback<M, F> rollback,
    UnaryOperator<M> maskMessage,
    UnaryOperator<R> maskReply,
    Predicate<R> replyMasked
) {

  /// Whether the requests are deduplicated by their message id
  public boolean deduplicated() {
    return checks.deduplicateOn() != null;
  }
}
