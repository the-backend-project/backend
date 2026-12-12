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
  /// The longest an assertion may be valid for, from when it is used to when it expires. An assertion can be used once
  /// whatever its lifetime, as its `jti` is claimed for good, so the limit only bounds how long one that is stolen
  /// before it is used can be used by the thief. An hour fits the lifetimes of the client libraries which make
  /// assertions of up to an hour, e.g. MSAL with 10 minutes and Authlib with an hour, which like others are configured
  /// with the issuer as the audience.
  static final Duration maxLifetime = Duration.ofHours(1);
  /// The difference between the clocks of the client and the identity provider that is accepted
  static final Duration clockSkew = Duration.ofSeconds(10);
  /// The longest `jti` accepted, which is stored in the event log
  static final int maxJtiLength = 200;

  private final String issuer;
  private final Clock clock;

  /// @param issuer the issuer, which is the only audience of the assertions
  ClientAssertions(URI issuer, Clock clock) {
    this.issuer = issuer.toString();
    this.clock = clock;
  }

  /// A client assertion of a client, parsed, whose claims are checked without parsing it again
  ///
  /// @param jwt      the assertion as sent
  /// @param clientId its `iss`, which is its `sub` too
  /// @param claims   its claims, not yet checked
  record Assertion(String jwt, String clientId, JWTClaimsSet claims) {}

  /// The client assertion, if it is a JWT of a client: its `iss` is its `sub` too, and a valid client id. Its
  /// signature and other claims are not checked here.
  ///
  /// @return the assertion, or null if it isn't one of a client
  static Assertion parse(String jwt) {
    if (jwt == null)
      return null;
    try {
      JWTClaimsSet claims = SignedJWT.parse(jwt).getJWTClaimsSet();
      String issuer = claims.getIssuer();
      return Clients.isValidClientId(issuer) && issuer.equals(claims.getSubject()) ? new Assertion(jwt, issuer, claims) : null;
    } catch (ParseException e) {
      return null;
    }
  }

  /// The `jti` of a client assertion whose claims are valid, or why they aren't
  ///
  /// @param jti     the `jti`, or null if the claims are invalid
  /// @param invalid why the claims are invalid, for the event log only, or null if they are valid
  record Checked(String jti, String invalid) {

    static Checked invalid(String reason) {
      return new Checked(null, reason);
    }

  }

  /// The claims of a client assertion checked: for the identity provider alone, as its `aud` is the issuer and
  /// nothing else, as draft-ietf-oauth-rfc7523bis requires, expiring within [#maxLifetime] and not expired, not valid
  /// only later, nor issued later, and with a `jti` of at most [#maxJtiLength] characters. A time claim which isn't a
  /// time is invalid, rather than taken as missing. The signature is not verified here.
  Checked check(Assertion assertion) {
    JWTClaimsSet claims = assertion.claims();
    Instant now = clock.instant();
    // An assertion for the token endpoint, or for others too, may have been made for another authorization server which
    // gave this one's token endpoint as its own, and be used here by that server, which is the audience injection of
    // draft-ietf-oauth-rfc7523bis
    if (!List.of(issuer).equals(claims.getAudience()))
      return Checked.invalid("The audience of the client assertion is not the issuer alone");
    // The getters of the times give null for a claim which isn't a time, as for one which is missing. Nimbus refuses to
    // parse a JWT with such registered claims, but the claims are checked here too, so that a time which isn't one is
    // never taken as missing whatever the parser does.
    for (String claim : List.of("exp", "nbf", "iat")) {
      if (claims.getClaim(claim) != null && date(claims, claim) == null)
        return Checked.invalid("The " + claim + " of the client assertion is not a time");
    }
    Date expiry = claims.getExpirationTime();
    if (expiry == null)
      return Checked.invalid("The client assertion has no exp");
    if (!expiry.toInstant().isAfter(now.minus(clockSkew)))
      return Checked.invalid("The client assertion has expired");
    if (expiry.toInstant().isAfter(now.plus(maxLifetime).plus(clockSkew)))
      return Checked.invalid("The client assertion is valid for longer than " + maxLifetime.toMinutes() + " minutes");
    if (claims.getNotBeforeTime() != null && claims.getNotBeforeTime().toInstant().isAfter(now.plus(clockSkew)))
      return Checked.invalid("The client assertion is not valid yet");
    if (claims.getIssueTime() != null && claims.getIssueTime().toInstant().isAfter(now.plus(clockSkew)))
      return Checked.invalid("The client assertion is issued in the future");
    String jti = claims.getJWTID();
    if (jti == null || jti.isEmpty() || jti.length() > maxJtiLength)
      return Checked.invalid("The jti of the client assertion is missing or longer than " + maxJtiLength + " characters");
    return new Checked(jti, null);
  }

  private static Date date(JWTClaimsSet claims, String claim) {
    try {
      return claims.getDateClaim(claim);
    } catch (ParseException e) {
      return null;
    }
  }

}
