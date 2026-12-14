package com.github.thxmasj.backend.transport.inbox;

import java.util.function.Function;

/// A received message, which is invalid, refused or valid
///
/// @param invalidReason why the message is invalid, or null if it isn't
/// @param refusal       the refusal of the message, or null if it isn't refused
/// @param validValue    the valid message, or null if it is invalid or refused
/// @param <V> the valid message
/// @param <F> the refusal
record Validation<V, F>(String invalidReason, F refusal, V validValue) {

  static <V, F> Validation<V, F> invalid(String reason) {
    return new Validation<>(reason, null, null);
  }

  static <V, F> Validation<V, F> refused(F refusal) {
    return new Validation<>(null, refusal, null);
  }

  static <V, F> Validation<V, F> valid(V validValue) {
    return new Validation<>(null, null, validValue);
  }

  boolean isInvalid() {
    return invalidReason != null;
  }

  boolean isRefused() {
    return refusal != null;
  }

  /// The validation of the valid value by the next check, or this one if it isn't valid
  ///
  /// @param check validates the valid value further
  @SuppressWarnings("unchecked")
  <W> Validation<W, F> then(Function<V, Validation<W, F>> check) {
    return isInvalid() || isRefused() ? (Validation<W, F>) this : check.apply(validValue);
  }

  /// The valid value as the function maps it, or this if it isn't valid
  <W> Validation<W, F> map(Function<V, W> mapping) {
    return then(v -> valid(mapping.apply(v)));
  }
}
