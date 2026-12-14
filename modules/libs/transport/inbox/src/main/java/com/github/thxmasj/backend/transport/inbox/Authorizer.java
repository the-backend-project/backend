package com.github.thxmasj.backend.transport.inbox;

import java.util.Objects;
import java.util.function.BiFunction;

/// The authorizer of the messages of an inbox request, which says whether it may authorize a message by a credential
/// which may be used once, with [Authorization#authorizedOnce]. The inbox claims the one-time ids only of the messages
/// of inbox requests whose authorizer may give them, so that the others don't have the transitions to claim them. An
/// authorizer given as a plain function may not: a message it authorizes once fails, rather than being let through
/// without its one-time id claimed.
///
/// @param <M> the message
/// @param <T> the parsed body
/// @param <F> the refusal of an unauthorized message
@FunctionalInterface
public interface Authorizer<M, T, F> extends BiFunction<M, T, Authorization<F>> {

  /// Whether it may authorize a message by a credential which may be used once
  default boolean authorizesOnce() {
    return false;
  }

  /// The authorizer, which may authorize a message by a credential which may be used once
  static <M, T, F> Authorizer<M, T, F> once(BiFunction<M, T, Authorization<F>> authorizer) {
    Objects.requireNonNull(authorizer, "authorizer");
    return new Authorizer<>() {
      @Override
      public Authorization<F> apply(M message, T content) {
        return authorizer.apply(message, content);
      }

      @Override
      public boolean authorizesOnce() {
        return true;
      }
    };
  }

  /// Whether the authorizer, which may be null for none, may authorize a message by a credential which may be used once
  static boolean authorizesOnce(BiFunction<?, ?, ?> authorizer) {
    return authorizer instanceof Authorizer<?, ?, ?> a && a.authorizesOnce();
  }
}
