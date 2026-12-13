package com.github.thxmasj.backend.transport.inbox;

import com.github.thxmasj.backend.core.EntityType;
import java.util.List;
import java.util.Objects;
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
    InboxRequest entityType,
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

  /// @throws NullPointerException if a component is null, except the rollback
  /// @throws IllegalArgumentException if the request has no process, a process without a content predicate isn't the
  ///                                  last one, a process has a description exactly when it has no content predicate,
  ///                                  the routes of the checks aren't one per process, a request which is
  ///                                  not stored is deduplicated, or a rollback is given to a request which isn't
  ///                                  deduplicated, has processes of more than one entity type, or has an authorizer
  ///                                  and a rollback without one or the other way round
  public RequestDefinition {
    Objects.requireNonNull(entityType, "entityType");
    Objects.requireNonNull(matcher, "matcher");
    Objects.requireNonNull(checks, "checks");
    Objects.requireNonNull(normalizer, "normalizer");
    Objects.requireNonNull(maskMessage, "maskMessage");
    Objects.requireNonNull(maskReply, "maskReply");
    Objects.requireNonNull(replyMasked, "replyMasked");
    processes = List.copyOf(processes);
    customReplies = List.copyOf(customReplies);
    String name = entityType.name();
    if (processes.isEmpty())
      throw new IllegalArgumentException("The process of the request " + name + " is missing");
    if (checks.routes() == null || checks.routes().size() != processes.size())
      throw new IllegalArgumentException("The checks of the request " + name + " must have a route for each process");
    for (int i = 0; i < processes.size() - 1; i++) {
      if (checks.routes().get(i).content() == null)
        throw new IllegalArgumentException("A process of the request " + name + " without a content predicate must be the last one");
    }
    for (int i = 0; i < processes.size(); i++) {
      if ((processes.get(i).description() == null) != (checks.routes().get(i).content() == null))
        throw new IllegalArgumentException(processes.get(i).description() == null ?
            "A process of the request " + name + " with a content predicate needs a description of it" :
            "A process of the request " + name + " without a content predicate can't have a description of one");
    }
    if (entityType instanceof EntityType.NotStored && checks.deduplicateOn() != null)
      throw new IllegalArgumentException("The request " + name + " is not stored, so it can't be deduplicated");
    if (rollback != null) {
      if (checks.deduplicateOn() == null)
        throw new IllegalArgumentException("The request " + name + " can't have a rollback, as a request is rolled back by its message id, which it hasn't");
      if (processes.stream().map(InboxProcess::entityType).distinct().count() > 1)
        throw new IllegalArgumentException("The processes of the request " + name + ", which can be rolled back, must have the same entity type");
      if ((rollback.checks().authorizer() == null) != (checks.authorizer() == null))
        throw new IllegalArgumentException(checks.authorizer() != null ?
            "The rollback of the request " + name + " needs an authorizer, as the message id of a request is the authorized subject's" :
            "The rollback of the request " + name + " can't have an authorizer, as the request has none to give its message id a subject");
    }
  }

  /// Whether the requests are deduplicated by their message id
  public boolean deduplicated() {
    return checks.deduplicateOn() != null;
  }
}
