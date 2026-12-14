package com.github.thxmasj.backend.transport.inbox;

/// Validates an input, which it finds invalid, refused or valid
///
/// @param <I> the input
/// @param <V> the valid value
/// @param <F> the refusal
@FunctionalInterface
interface Validator<I, V, F> {

  Validation<V, F> validate(I input);
}
