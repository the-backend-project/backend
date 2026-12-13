package com.github.thxmasj.backend.transport.inbox;

import java.util.Objects;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/// How the rollbacks of an inbox request are checked, and normalized before a repeated rollback is compared with the
/// first one
///
/// @param matcher whether a message is a rollback of a request of the inbox request
/// @param checks the checks of a rollback, without routes
/// @param normalizer normalizes a rollback before it is compared
/// @param <M> the message
/// @param <F> the refusal of an unauthorized rollback
public record InboxRollback<M, F>(Predicate<M> matcher, Checks<M, ?, F> checks, UnaryOperator<M> normalizer) {

  /// @throws NullPointerException if a component is null, or the checks have no `deduplicateOn`, which gives the
  ///                              message id of the request rolled back
  /// @throws IllegalArgumentException if the checks have routes, as a rollback has no processes
  public InboxRollback {
    Objects.requireNonNull(matcher, "matcher");
    Objects.requireNonNull(checks, "checks");
    Objects.requireNonNull(normalizer, "normalizer");
    Objects.requireNonNull(checks.deduplicateOn(), "deduplicateOn of the checks of a rollback");
    if (checks.routes() != null)
      throw new IllegalArgumentException("The checks of a rollback can't have routes, as a rollback has no processes");
  }
}
