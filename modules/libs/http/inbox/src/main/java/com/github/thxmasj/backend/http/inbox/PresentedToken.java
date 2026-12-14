package com.github.thxmasj.backend.http.inbox;

import com.github.thxmasj.backend.http.HttpRequest;
import java.util.List;
import java.util.Optional;

/// The access token a request presents in its `Authorization` header, with the scheme it is sent with: `Bearer`, RFC
/// 6750 section 2.1, or `DPoP`, RFC 9449 section 7.1. The authorizers of [HttpInbox] and an application answering a
/// request at once both find it here, so that they agree on whether a request has a token.
///
/// @param scheme the scheme of the `Authorization` header
/// @param token  the token, not empty
public record PresentedToken(Scheme scheme, String token) {

  public enum Scheme {
    /// A bearer token, which anyone who holds it can use
    Bearer,
    /// A token bound to a key, sent with a DPoP proof made with the key in the `DPoP` header
    DPoP
  }

  /// The token of the single `Authorization` header of the request, whose scheme is compared ignoring case, as RFC 9110
  /// section 11.1 says
  ///
  /// @return the token, or empty if the request has no `Authorization` header, several, one of another scheme, or one
  ///         with an empty token, e.g. `Bearer` followed by spaces only
  public static Optional<PresentedToken> of(HttpRequest<?> request) {
    List<String> authorizations = request.headerValues("Authorization");
    if (authorizations.size() != 1)
      return Optional.empty();
    String authorization = authorizations.getFirst();
    for (Scheme scheme : Scheme.values()) {
      String prefix = scheme.name() + " ";
      if (authorization.regionMatches(true, 0, prefix, 0, prefix.length())) {
        String token = authorization.substring(prefix.length()).trim();
        return token.isEmpty() ? Optional.empty() : Optional.of(new PresentedToken(scheme, token));
      }
    }
    return Optional.empty();
  }
}
