package com.github.thxmasj.backend.identityprovider.api;

import com.github.thxmasj.backend.identityprovider.Clients;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.net.URI;
import java.text.ParseException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;

/// The client assertions of `private_key_jwt`, RFC 7523 sections 2.2 and 3, and OpenID Connect Core section 9: JWTs a
/// client signs with its private key to authenticate to the token endpoint. Their claims, which don't depend on the
/// client, are checked here. The token request verifies the signature with the keys of the client, and claims the
/// `jti`, so that an assertion can be used once.
final class ClientAssertions {

  /// The `client_assertion_type` of a JWT, RFC 7523 section 2.2
  static final String Type = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer";
  /// The longest an assertion may be valid for, from when it is used to when it expires. A short lifetime keeps few
  /// assertions to be refused as used, and leaves a stolen one little time.
  static final Duration maxLifetime = Duration.ofSeconds(120);
  /// The difference between the clocks of the client and the identity provider that is accepted
  static final Duration clockSkew = Duration.ofSeconds(10);
  /// The longest `jti` accepted, which is stored in the event log
  static final int maxJtiLength = 200;

  private final List<String> audiences;
  private final Clock clock;

  /// @param issuer the issuer, which is the audience of the assertions, as is its token endpoint
  ClientAssertions(URI issuer, Clock clock) {
    String base = issuer.toString().replaceAll("/+$", "");
    this.audiences = List.of(issuer.toString(), base, base + "/token");
    this.clock = clock;
  }

  /// The client id of a client assertion: its `iss`, which must be its `sub` too, and a valid client id, or null if
  /// it isn't the assertion of a client
  static String clientId(String jwt) {
    if (jwt == null)
      return null;
    try {
      JWTClaimsSet claims = SignedJWT.parse(jwt).getJWTClaimsSet();
      String issuer = claims.getIssuer();
      return Clients.isValidClientId(issuer) && issuer.equals(claims.getSubject()) ? issuer : null;
    } catch (ParseException e) {
      return null;
    }
  }

  /// The `jti` of a client assertion of the client, if its claims are valid: issued by the client for the identity
  /// provider, expiring within [#maxLifetime] and not expired, not valid only later, and with a `jti` of at most
  /// [#maxJtiLength] characters. The signature is not verified here.
  ///
  /// @return the `jti`, or null if the claims are invalid
  String jti(String jwt, String clientId) {
    if (clientId == null || !clientId.equals(clientId(jwt)))
      return null;
    JWTClaimsSet claims;
    try {
      claims = SignedJWT.parse(jwt).getJWTClaimsSet();
    } catch (ParseException e) {
      return null;
    }
    Instant now = clock.instant();
    Date expiry = claims.getExpirationTime();
    if (claims.getAudience() == null || claims.getAudience().stream().noneMatch(audiences::contains))
      return null;
    if (expiry == null
        || !expiry.toInstant().isAfter(now.minus(clockSkew))
        || expiry.toInstant().isAfter(now.plus(maxLifetime).plus(clockSkew)))
      return null;
    if (claims.getNotBeforeTime() != null && claims.getNotBeforeTime().toInstant().isAfter(now.plus(clockSkew)))
      return null;
    if (claims.getIssueTime() != null && claims.getIssueTime().toInstant().isAfter(now.plus(clockSkew)))
      return null;
    String jti = claims.getJWTID();
    if (jti == null || jti.isEmpty() || jti.length() > maxJtiLength)
      return null;
    return jti;
  }

}
