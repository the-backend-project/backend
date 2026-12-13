package com.github.thxmasj.backend.transport.inbox;

/// A received message, which is invalid, refused or routed, to the process with the index if it is a request
///
/// @param <M> the message
/// @param <T> the parsed body
/// @param <F> the refusal
public record Validation<M, T, F>(String invalidReason, F refusal, RoutedRequest<M, T> routedRequest, int process) {

  public static <M, T, F> Validation<M, T, F> invalid(String reason) {
    return new Validation<>(reason, null, null, -1);
  }

  public static <M, T, F> Validation<M, T, F> refused(F refusal) {
    return new Validation<>(null, refusal, null, -1);
  }

  public Dispatch<M, T> dispatch() {
    return new Dispatch<>(routedRequest, process);
  }

  public boolean isInvalid() {
    return invalidReason != null;
  }

  public boolean isRefused() {
    return refusal != null;
  }
}
