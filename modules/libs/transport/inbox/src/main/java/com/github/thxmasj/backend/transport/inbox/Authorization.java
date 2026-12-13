package com.github.thxmasj.backend.transport.inbox;

/// The outcome of an inbox request's authorizer: the subject a message is authorized for, or the refusal of it. The
/// refusal, of type `F`, is what the transport answers the message with, e.g. an HTTP status code and a challenge.
///
/// @param <F> the refusal
public sealed interface Authorization<F> {

  /// @param subject the subject the message is authorized for, e.g. the client sending it, which its message id is
  ///                the subject's
  record Authorized<F>(String subject) implements Authorization<F> {

    /// @throws NullPointerException if the subject is null
    public Authorized {
      java.util.Objects.requireNonNull(subject, "subject");
    }
  }

  /// @param refusal the refusal of the message
  record Refused<F>(F refusal) implements Authorization<F> {

    public Refused {
      java.util.Objects.requireNonNull(refusal, "refusal");
    }

    @Override
    public String subject() {
      throw new IllegalStateException("Not authorized: " + refusal);
    }
  }

  static <F> Authorization<F> authorized(String subject) {
    return new Authorized<>(subject);
  }

  static <F> Authorization<F> refused(F refusal) {
    return new Refused<>(refusal);
  }

  /// The subject the message is authorized for
  ///
  /// @throws IllegalStateException if the message is refused
  default String subject() {
    throw new IllegalStateException("Not authorized");
  }

  default boolean isRefused() {
    return this instanceof Refused<F>;
  }

  /// The refusal, if the message is refused
  ///
  /// @throws IllegalStateException if the message is authorized
  default F refusal() {
    if (this instanceof Refused<F> refused)
      return refused.refusal();
    throw new IllegalStateException("Not refused");
  }
}
