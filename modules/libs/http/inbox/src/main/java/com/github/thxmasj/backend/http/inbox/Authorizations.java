package com.github.thxmasj.backend.http.inbox;

import com.github.thxmasj.backend.transport.inbox.Authorization;
import jakarta.annotation.Nullable;

/// The outcomes of the authorizers of HTTP inbox requests: a request is authorized for a subject, or refused as an
/// HTTP response says, e.g. with 401 Unauthorized and a challenge
public final class Authorizations {

  private Authorizations() {}

  public static Authorization<Refused> authorized(String subject) {
    return Authorization.authorized(subject);
  }

  /// A refusal answered with 400 Bad Request
  public static Authorization<Refused> refused(String reason) {
    return Authorization.refused(new Refused(400, null, reason));
  }

  /// Authorized for the subject, or refused with 400 Bad Request if there is none
  public static Authorization<Refused> authorizedElse(@Nullable String subject, String reason) {
    return subject != null ? authorized(subject) : refused(reason);
  }
}
