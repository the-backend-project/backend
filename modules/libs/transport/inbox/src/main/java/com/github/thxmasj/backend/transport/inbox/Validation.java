package com.github.thxmasj.backend.transport.inbox;

/// A received message, which is invalid, refused or routed, to the process with the index if it is a request
///
/// @param oneTimeId the one-time id of the credential the message is authorized by, which is claimed before it is
///                  dispatched, or null if it has none (see [Authorization#authorizedOnce])
/// @param reused    the refusal of the message if its one-time id was claimed before
/// @param <M> the message
/// @param <T> the parsed body
/// @param <F> the refusal
record Validation<M, T, F>(String invalidReason, F refusal, RoutedRequest<M, T> routedRequest, int process, String oneTimeId, F reused) {

  static <M, T, F> Validation<M, T, F> invalid(String reason) {
    return new Validation<>(reason, null, null, -1, null, null);
  }

  static <M, T, F> Validation<M, T, F> refused(F refusal) {
    return new Validation<>(null, refusal, null, -1, null, null);
  }

  Dispatch<M, T> dispatch() {
    return new Dispatch<>(routedRequest, process);
  }

  /// Whether the message is authorized by a credential which may be used once, whose id is to be claimed
  boolean isAuthorizedOnce() {
    return oneTimeId != null;
  }

  boolean isInvalid() {
    return invalidReason != null;
  }

  boolean isRefused() {
    return refusal != null;
  }
}
