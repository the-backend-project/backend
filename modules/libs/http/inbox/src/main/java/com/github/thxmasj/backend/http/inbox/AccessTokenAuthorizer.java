package com.github.thxmasj.backend.http.inbox;

import com.github.thxmasj.backend.core.Validated;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.inbox.PresentedToken.Scheme;
import com.github.thxmasj.backend.transport.inbox.Authorization;
import com.github.thxmasj.backend.transport.inbox.Authorizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;

/// The authorizers of [HttpInbox] of requests with access tokens: bearer tokens of RFC 6750, tokens bound to a key of
/// the client by DPoP, RFC 9449, or either. A token bound to a key is refused as a bearer token, as the binding is what
/// keeps a stolen token from being used, and a token which isn't bound is refused with DPoP, which it isn't for.
///
/// A DPoP proof is verified against the request and the token, and its `jti` is claimed with
/// [Authorization#authorizedOnce], so that it is used once.
///
/// @param schemes  the schemes the tokens may be sent with
/// @param proofs   the DPoP proofs, or null if only bearer tokens are accepted
/// @param verify   the claims of a token, or empty if it is invalid or expired
/// @param realm    the realm of the challenges, or null for none
/// @param subject  the subject the request is authorized for, of the token and its claims, or empty to refuse the token
///                 as invalid
/// @param requiredScopes the scopes the token must have
record AccessTokenAuthorizer<T>(
    Set<Scheme> schemes,
    DPoPProofs proofs,
    Function<String, Optional<AccessTokenVerifier.AccessToken>> verify,
    String realm,
    BiFunction<String, AccessTokenVerifier.AccessToken, Optional<String>> subject,
    List<String> requiredScopes
) implements Authorizer<HttpRequest<byte[]>, T, Refused> {

  /// A token bound by DPoP is authorized once, for the `jti` of its proof
  @Override
  public boolean authorizesOnce() {
    return schemes.contains(Scheme.DPoP);
  }


  AccessTokenAuthorizer {
    if (schemes.contains(Scheme.DPoP) && proofs == null)
      throw new NullPointerException("proofs");
    schemes = Set.copyOf(schemes);
    requiredScopes = List.copyOf(requiredScopes);
  }

  @Override
  public Authorization<Refused> apply(HttpRequest<byte[]> request, T content) {
    List<String> authorizations = request.headerValues("Authorization");
    if (authorizations.isEmpty())
      return Authorization.refused(new Refused(401, challenge(null, null, null, null), "Authorization header missing"));
    // A request with several Authorization headers is malformed (RFC 6750 section 3.1), and a proxy in front may
    // have checked another one than the first
    if (authorizations.size() > 1)
      return refused(400, null, "invalid_request", "Several Authorization headers", null);
    Optional<PresentedToken> presented = PresentedToken.of(request);
    // An empty token is no token, so it is refused without an error, as a request without one is
    if (presented.isEmpty() && PresentedToken.scheme(authorizations.getFirst()).filter(schemes::contains).isPresent())
      return Authorization.refused(new Refused(401, challenge(null, null, null, null), "Authorization token is empty"));
    if (presented.isEmpty() || !schemes.contains(presented.get().scheme()))
      return Authorization.refused(new Refused(401, challenge(null, null, null, null), "Authorization token is not of type " + schemeNames()));
    Scheme scheme = presented.get().scheme();
    String token = presented.get().token();
    var claims = verify.apply(token);
    if (claims.isEmpty())
      return refused(401, scheme, "invalid_token", scheme + " token is invalid or expired", null);
    DPoPProofs.Proof proof = null;
    if (scheme == Scheme.Bearer && claims.get().isBound())
      return wrongScheme(Scheme.DPoP, "The access token is bound to a key", "must be sent with DPoP");
    if (scheme == Scheme.DPoP) {
      if (!claims.get().isBound())
        return wrongScheme(Scheme.Bearer, "The access token is not bound to a key", "must be sent as a bearer token");
      List<String> proofHeaders = request.headerValues("DPoP");
      if (proofHeaders.size() > 1)
        return refused(401, scheme, "invalid_dpop_proof", "Several DPoP headers", null);
      Validated<DPoPProofs.Proof> verified = proofs.verify(proofHeaders.isEmpty() ? null : proofHeaders.getFirst(), request, token);
      if (verified.isInvalid())
        return refused(401, scheme, "invalid_dpop_proof", verified.invalidReason(), null);
      proof = verified.validValue();
      if (!proof.jkt().equals(claims.get().jkt()))
        return refused(401, scheme, "invalid_dpop_proof", "The DPoP proof is not signed by the key the access token is bound to", null);
    }
    var authorized = subject.apply(token, claims.get());
    if (authorized.isEmpty())
      return refused(401, scheme, "invalid_token", scheme + " token is invalid or expired", null);
    for (String requiredScope : requiredScopes) {
      if (!claims.get().scopes().contains(requiredScope))
        return refused(403, scheme, "insufficient_scope", scheme + " token lacks the scope " + requiredScope, String.join(" ", requiredScopes));
    }
    if (proof == null)
      return Authorizations.authorized(authorized.get());
    String reused = "The DPoP proof was used before";
    return Authorization.authorizedOnce(
        authorized.get(),
        "DPoP " + proof.id(),
        new Refused(401, challenge(Scheme.DPoP, "invalid_dpop_proof", reused, null), reused)
    );
  }

  /// A valid token sent with the scheme it isn't for, refused as invalid with that scheme. If the token's own scheme is
  /// accepted, the client is told to send it so, with the challenge of that scheme too, e.g. with the algorithms of the
  /// proofs.
  ///
  /// @param tokenScheme the scheme the token is for
  /// @param why         why the token is refused with the scheme it was sent with
  /// @param instead     how to send it instead, if its own scheme is accepted
  private Authorization<Refused> wrongScheme(Scheme tokenScheme, String why, String instead) {
    Scheme sent = tokenScheme == Scheme.DPoP ? Scheme.Bearer : Scheme.DPoP;
    if (!schemes.contains(tokenScheme))
      return refused(401, sent, "invalid_token", why, null);
    String description = why + ", and " + instead;
    String challenges = challenge(sent, realm, "invalid_token", description, null) + ", " + challenge(tokenScheme, realm, null, null, null);
    return Authorization.refused(new Refused(401, challenges, description));
  }

  private Authorization<Refused> refused(int statusCode, Scheme scheme, String error, String description, String scope) {
    return Authorization.refused(new Refused(statusCode, challenge(scheme, error, description, scope), description));
  }

  private String schemeNames() {
    return String.join(" or ", schemes.stream().map(Scheme::name).sorted().toList());
  }

  /// The challenge of the scheme with the error, or of every scheme accepted if it is null, as one value of a
  /// `WWW-Authenticate` header
  private String challenge(Scheme scheme, String error, String description, String scope) {
    var challenges = new ArrayList<String>();
    for (Scheme accepted : List.of(Scheme.Bearer, Scheme.DPoP)) {
      if (schemes.contains(accepted) && (scheme == null || scheme == accepted))
        challenges.add(challenge(accepted, realm, error, description, scope));
    }
    return String.join(", ", challenges);
  }

  /// The challenge of RFC 6750 section 3, or of RFC 9449 section 7.1, with the algorithms of the proofs
  static String challenge(Scheme scheme, String realm, String error, String description, String scope) {
    var parameters = new ArrayList<String>();
    if (realm != null)
      parameters.add("realm=\"" + realm + "\"");
    if (scheme == Scheme.DPoP)
      parameters.add("algs=\"" + String.join(" ", DPoPProofs.algorithms) + "\"");
    if (error != null) {
      parameters.add("error=\"" + error + "\"");
      parameters.add("error_description=\"" + description + "\"");
    }
    if (scope != null)
      parameters.add("scope=\"" + scope + "\"");
    return parameters.isEmpty() ? scheme.name() : scheme.name() + " " + String.join(", ", parameters);
  }
}
