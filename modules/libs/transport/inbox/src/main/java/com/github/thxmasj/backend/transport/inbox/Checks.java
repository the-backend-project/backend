package com.github.thxmasj.backend.transport.inbox;

import com.github.thxmasj.backend.core.Validated;
import java.util.List;
import java.util.function.BiFunction;
import java.util.function.Function;

/// What an inbox request checks a message with: its body, its message id, its authorization and the processes it is
/// routed to. A rollback has no processes, so its `routes` is null.
///
/// @param contentParser parses the body of a message
/// @param deduplicateOn gives the message id of a message from its body, or null for no message id
/// @param authorizer authorizes a message from its body, or null for no authorization
/// @param routes the processes a message is routed to, in order, or null for a rollback
/// @param <M> the message
/// @param <T> the parsed body
/// @param <F> the refusal of an unauthorized message
public record Checks<M, T, F>(
    Function<M, Validated<T>> contentParser,
    BiFunction<M, T, Validated<String>> deduplicateOn,
    BiFunction<M, T, Authorization<F>> authorizer,
    List<Route<M, T>> routes
) {

  public Checks {
    if (contentParser == null)
      throw new NullPointerException("contentParser");
  }
}
