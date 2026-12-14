package com.github.thxmasj.backend.transport.inbox;

/// A valid message to dispatch to the process with the index, or to the entity of the request it rolls back
///
/// @param process   the index of the process, or -1 for a rollback
/// @param oneTimeId the one-time id of the credential the message is authorized by, which the inbox claims before it
///                  dispatches the message, or null if there is none
/// @param <M> the message
/// @param <T> the parsed body
/// @param <F> the refusal
record Dispatch<M, T, F>(RoutedRequest<M, T> routedRequest, int process, OneTimeId<F> oneTimeId) {

  /// Whether the message is authorized by a credential which may be used once, whose id is to be claimed
  boolean isAuthorizedOnce() {
    return oneTimeId != null;
  }
}
