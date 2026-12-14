package com.github.thxmasj.backend.transport.inbox;

/// The outcome of an inbox request's authorizer: the subject a message is authorized for, or the refusal of it. The
/// refusal, of type `F`, is what the transport answers the message with, e.g. an HTTP status code and a challenge.
///
/// @param <F> the refusal
public sealed interface Authorization<F> {

  /// @param subject   the subject the message is authorized for, e.g. the client sending it, which its message id is
  ///                  the subject's
  /// @param oneTimeId the id of a credential of the message which may be used once, e.g. a proof of possession of a
  ///                  key, which the inbox claims before it dispatches the message, or null if there is none
  /// @param reused    the refusal of a message whose one-time id was claimed before, or null if it has none
  record Authorized<F>(String subject, String oneTimeId, F reused) implements Authorization<F> {

    /// @throws NullPointerException     if the subject is null
    /// @throws IllegalArgumentException if there is a one-time id without a refusal of its reuse, or the other way round
    public Authorized {
      java.util.Objects.requireNonNull(subject, "subject");
      if ((oneTimeId == null) != (reused == null))
        throw new IllegalArgumentException("A one-time id needs the refusal of its reuse, and the refusal a one-time id");
    }

    public Authorized(String subject) {
      this(subject, null, null);
    }

    @Override
    public boolean isOnce() {
      return oneTimeId != null;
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

  /// Authorized for the subject by a credential which may be used once, e.g. a DPoP proof of RFC 9449. The inbox
  /// claims the one-time id before it dispatches the message, also across the instances of the application, and refuses
  /// the message with the refusal if the id was claimed before (see [InboxMessageIds]). The ids are shared by every
  /// inbox request and transport of a state machine, so they must be unique across them, e.g. the `jti` of a proof with
  /// the key it is signed with. Rollbacks claim them too. Only an [Authorizer] which says it may
  /// ([Authorizer#authorizesOnce()]) can authorize a message this way, as only its inbox requests have the transitions
  /// claiming the ids.
  ///
  /// @param oneTimeId the id of the credential
  /// @param reused    the refusal of a message whose credential was used before
  static <F> Authorization<F> authorizedOnce(String subject, String oneTimeId, F reused) {
    return new Authorized<>(subject, java.util.Objects.requireNonNull(oneTimeId, "oneTimeId"), java.util.Objects.requireNonNull(reused, "reused"));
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

  /// Whether the message is authorized by a credential which may be used once, see [#authorizedOnce]
  default boolean isOnce() {
    return false;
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
