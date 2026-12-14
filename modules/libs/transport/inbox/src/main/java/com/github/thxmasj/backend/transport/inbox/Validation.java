package com.github.thxmasj.backend.transport.inbox;

/// A received message, which is invalid, refused or routed, to the process with the index if it is a request
///
/// @param invalidReason why the message is invalid, or null if it isn't
/// @param authorization the authorization of the message, refused or authorized, or null if the inbox request has no
///                      authorizer or the message is invalid
/// @param <M> the message
/// @param <T> the parsed body
/// @param <F> the refusal
record Validation<M, T, F>(String invalidReason, Authorization<F> authorization, RoutedRequest<M, T> routedRequest, int process) {

  static <M, T, F> Validation<M, T, F> invalid(String reason) {
    return new Validation<>(reason, null, null, -1);
  }

  static <M, T, F> Validation<M, T, F> refused(Authorization<F> refused) {
    return new Validation<>(null, refused, null, -1);
  }

  Dispatch<M, T> dispatch() {
    return new Dispatch<>(routedRequest, process);
  }

  boolean isInvalid() {
    return invalidReason != null;
  }

  boolean isRefused() {
    return authorization != null && authorization.isRefused();
  }

  /// The refusal of the message
  ///
  /// @throws IllegalStateException if the message isn't refused
  F refusal() {
    if (!isRefused())
      throw new IllegalStateException("Not refused");
    return authorization.refusal();
  }
}
