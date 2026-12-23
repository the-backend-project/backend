package com.github.thxmasj.backend.http.inbox;

import static com.github.thxmasj.backend.http.inbox.TestProofs.ath;
import static com.github.thxmasj.backend.http.inbox.TestProofs.claims;
import static com.github.thxmasj.backend.http.inbox.TestProofs.ecKey;
import static com.github.thxmasj.backend.http.inbox.TestProofs.proof;
import static com.github.thxmasj.backend.http.inbox.TestProofs.thumbprint;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.thxmasj.backend.http.Headers;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpRequest.Method;
import com.github.thxmasj.backend.http.inbox.PresentedToken.Scheme;
import com.github.thxmasj.backend.transport.inbox.Authorization;
import com.github.thxmasj.backend.transport.inbox.Authorization.Authorized;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import org.junit.jupiter.api.Test;

/// The authorizers of [HttpInbox] of bearer tokens and of tokens bound by DPoP, and [PresentedToken], which parses the
/// `Authorization` header for them
public class AccessTokenAuthorizerTest {

  private static final URI issuer = URI.create("https://idp.example.com");
  private static final Instant now = Instant.parse("2026-12-14T12:00:00Z");
  private static final RSAKey signingKey = signingKey();
  private static final ECKey clientKey = ecKey();
  private static final String url = "https://api.example.com/payments";
  private static final String algs = "algs=\"RS256 PS256 ES256\"";

  private final Clock clock = Clock.fixed(now, ZoneOffset.UTC);
  private final AccessTokenVerifier verifier = new AccessTokenVerifier(new JWKSet(signingKey).toPublicJWKSet().toString(), issuer, Set.of(), clock);
  private final DPoPProofs proofs = new DPoPProofs(URI.create("https://api.example.com"), clock);

  private final BiFunction<HttpRequest<byte[]>, Void, Authorization<Refused>> bearer = HttpInbox.bearerToken(verifier, "payments");
  private final BiFunction<HttpRequest<byte[]>, Void, Authorization<Refused>> dpop = HttpInbox.dpopToken(verifier, proofs, "payments");
  private final BiFunction<HttpRequest<byte[]>, Void, Authorization<Refused>> either = HttpInbox.accessToken(verifier, proofs, "payments");

  @Test
  public void boundTokenWithItsProofIsAuthorizedOnceForTheJtiOfTheProof() {
    String token = token(thumbprint(clientKey));
    var claims = claims("POST", url, now).claim("ath", ath(token));

    var authorization = dpop.apply(request(Headers.of("Authorization", "DPoP " + token, "DPoP", proof(clientKey, claims))), null);

    assertThat(authorization).isInstanceOf(Authorized.class);
    var authorized = (Authorized<Refused>) authorization;
    assertThat(authorized.subject()).isEqualTo("https://wallet.example.com");
    assertThat(authorized.oneTimeId()).isEqualTo("DPoP " + thumbprint(clientKey) + " " + claims.build().getJWTID());
    assertThat(authorized.reused()).isEqualTo(new Refused(
        401,
        "DPoP " + algs + ", error=\"invalid_dpop_proof\", error_description=\"The DPoP proof was used before\"",
        "The DPoP proof was used before"
    ));
  }

  /// A bearer token is refused where DPoP is required, with the challenge of DPoP
  @Test
  public void bearerTokenIsRefusedWhereDPoPIsRequired() {
    assertThat(dpop.apply(request(Headers.of("Authorization", "Bearer " + bearerToken())), null).refusal())
        .isEqualTo(new Refused(401, "DPoP " + algs, "Authorization token is not of type DPoP"));
    assertThat(dpop.apply(request(Headers.of()), null).refusal())
        .isEqualTo(new Refused(401, "DPoP " + algs, "Authorization header missing"));
  }

  /// A token bound to a key is refused as a bearer token, so a stolen one can't be used without the key. Where DPoP
  /// is accepted too, the client is told to use it, with its challenge.
  @Test
  public void boundTokenIsRefusedAsBearerToken() {
    var headers = Headers.of("Authorization", "Bearer " + token(thumbprint(clientKey)));
    assertThat(bearer.apply(request(headers), null).refusal())
        .isEqualTo(new Refused(
            401,
            "Bearer error=\"invalid_token\", error_description=\"The access token is bound to a key\"",
            "The access token is bound to a key"
        ));
    assertThat(either.apply(request(headers), null).refusal())
        .isEqualTo(new Refused(
            401,
            "Bearer error=\"invalid_token\", error_description=\"The access token is bound to a key, and must be sent with DPoP\", DPoP " + algs,
            "The access token is bound to a key, and must be sent with DPoP"
        ));
  }

  /// A token not bound to a key is refused with DPoP. Where bearer tokens are accepted too, the client is told to send
  /// it as one, with the challenge of bearer tokens.
  @Test
  public void unboundTokenIsRefusedWithDPoP() {
    String token = bearerToken();
    var headers = Headers.of("Authorization", "DPoP " + token, "DPoP", proof(clientKey, claims("POST", url, now).claim("ath", ath(token))));
    assertThat(dpop.apply(request(headers), null).refusal().challenge()).isEqualTo(
        "DPoP " + algs + ", error=\"invalid_token\", error_description=\"The access token is not bound to a key\""
    );
    assertThat(either.apply(request(headers), null).refusal().challenge()).isEqualTo(
        "DPoP " + algs + ", error=\"invalid_token\", error_description=\"The access token is not bound to a key, and must be sent as a bearer token\", Bearer"
    );
  }

  @Test
  public void boundTokenWithoutProofOrWithSeveralIsRefused() {
    String token = token(thumbprint(clientKey));
    String proof = proof(clientKey, claims("POST", url, now).claim("ath", ath(token)));
    assertThat(dpop.apply(request(Headers.of("Authorization", "DPoP " + token)), null).refusal()).isEqualTo(new Refused(
        401,
        "DPoP " + algs + ", error=\"invalid_dpop_proof\", error_description=\"The DPoP proof is missing\"",
        "The DPoP proof is missing"
    ));
    var several = Headers.builder().add("Authorization", "DPoP " + token).add("DPoP", proof).add("DPoP", proof).build();
    assertThat(dpop.apply(request(several), null).refusal().reason()).isEqualTo("Several DPoP headers");
  }

  @Test
  public void proofOfAnotherKeyThanTheTokenIsBoundToIsRefused() {
    String token = token(thumbprint(clientKey));
    var headers = Headers.of("Authorization", "DPoP " + token, "DPoP", proof(ecKey(), claims("POST", url, now).claim("ath", ath(token))));
    assertThat(dpop.apply(request(headers), null).refusal().reason())
        .isEqualTo("The DPoP proof is not signed by the key the access token is bound to");
  }

  @Test
  public void proofOfAnotherRequestOrTokenIsRefused() {
    String token = token(thumbprint(clientKey));
    var otherUrl = Headers.of("Authorization", "DPoP " + token, "DPoP", proof(clientKey, claims("POST", url + "/1", now).claim("ath", ath(token))));
    assertThat(dpop.apply(request(otherUrl), null).refusal().reason()).isEqualTo("The htu of the DPoP proof is not the URL of the request");
    var withoutAth = Headers.of("Authorization", "DPoP " + token, "DPoP", proof(clientKey, claims("POST", url, now)));
    assertThat(dpop.apply(request(withoutAth), null).refusal().reason()).isEqualTo("The DPoP proof has no ath");
  }

  @Test
  public void invalidBoundTokenIsRefusedAsInvalidToken() {
    var headers = Headers.of("Authorization", "DPoP not-a-token", "DPoP", proof(clientKey, claims("POST", url, now).claim("ath", ath("not-a-token"))));
    assertThat(dpop.apply(request(headers), null).refusal()).isEqualTo(new Refused(
        401,
        "DPoP " + algs + ", error=\"invalid_token\", error_description=\"DPoP token is invalid or expired\"",
        "DPoP token is invalid or expired"
    ));
  }

  @Test
  public void boundTokenWithoutRequiredScopeIsForbidden() {
    String token = token(thumbprint(clientKey));
    var headers = Headers.of("Authorization", "DPoP " + token, "DPoP", proof(clientKey, claims("POST", url, now).claim("ath", ath(token))));
    assertThat(HttpInbox.<Void>dpopToken(verifier, proofs, "admin").apply(request(headers), null).refusal().statusCode()).isEqualTo(403);
  }

  /// For an endpoint that takes both, e.g. UserInfo, as the clients of an issuer may get either kind of token
  @Test
  public void eitherKindOfTokenIsAuthorizedWhereBothAreTaken() {
    String bound = token(thumbprint(clientKey));
    var dpopHeaders = Headers.of("Authorization", "DPoP " + bound, "DPoP", proof(clientKey, claims("POST", url, now).claim("ath", ath(bound))));
    assertThat(either.apply(request(dpopHeaders), null)).isInstanceOf(Authorized.class);
    assertThat(((Authorized<Refused>) either.apply(request(dpopHeaders), null)).oneTimeId()).startsWith("DPoP ");
    assertThat(either.apply(request(Headers.of("Authorization", "Bearer " + bearerToken())), null))
        .isEqualTo(new Authorized<>("https://wallet.example.com"));
    // Bound to a key, so it is refused as a bearer token here too
    assertThat(either.apply(request(Headers.of("Authorization", "Bearer " + bound)), null).isRefused()).isTrue();
  }

  @Test
  public void requestWithoutTokenWhereBothAreTakenGetsTheChallengesOfBoth() {
    assertThat(either.apply(request(Headers.of()), null).refusal())
        .isEqualTo(new Refused(401, "Bearer, DPoP " + algs, "Authorization header missing"));
    assertThat(either.apply(request(Headers.of("Authorization", "Basic d2FsbGV0OnNlY3JldA==")), null).refusal().reason())
        .isEqualTo("Authorization token is not of type Bearer or DPoP");
  }

  /// An `Authorization` header with a scheme and only whitespace after it has no token, and is refused as a request
  /// without one, without an error, rather than as an invalid token
  @Test
  public void emptyTokenIsNoToken() {
    assertThat(PresentedToken.of(request(Headers.of("Authorization", "Bearer    ")))).isEmpty();
    assertThat(bearer.apply(request(Headers.of("Authorization", "Bearer    ")), null).refusal())
        .isEqualTo(new Refused(401, "Bearer", "Authorization token is empty"));
    assertThat(either.apply(request(Headers.of("Authorization", "dpop ")), null).refusal().reason())
        .isEqualTo("Authorization token is empty");
  }

  @Test
  public void presentedTokenIsOfTheSingleAuthorizationHeader() {
    assertThat(PresentedToken.of(request(Headers.of("Authorization", "bearer abc")))).contains(new PresentedToken(Scheme.Bearer, "abc"));
    assertThat(PresentedToken.of(request(Headers.of("Authorization", "DPoP abc ")))).contains(new PresentedToken(Scheme.DPoP, "abc"));
    assertThat(PresentedToken.of(request(Headers.of("Authorization", "Basic abc")))).isEmpty();
    assertThat(PresentedToken.of(request(Headers.of()))).isEmpty();
    var several = Headers.builder().add("Authorization", "Bearer abc").add("Authorization", "Bearer def").build();
    assertThat(PresentedToken.of(request(several))).isEmpty();
  }

  /// A token whose `cnf` isn't a thumbprint is bound in a way that isn't known, and can't be taken for a bearer token
  @Test
  public void tokenWithConfirmationWithoutThumbprintIsInvalid() {
    assertThat(verifier.verify(token(builder -> builder.claim("cnf", Map.of("x5t#S256", "abc"))))).isEmpty();
    assertThat(verifier.verify(token(builder -> builder.claim("cnf", "abc")))).isEmpty();
    assertThat(verifier.verify(token(thumbprint(clientKey))).orElseThrow().jkt()).isEqualTo(thumbprint(clientKey));
  }

  private static HttpRequest<byte[]> request(Headers headers) {
    return new HttpRequest<>(Method.POST, URI.create("/payments"), headers, null);
  }

  /// An access token bound to the key of the thumbprint
  private static String token(String jkt) {
    return token(builder -> builder.claim("cnf", Map.of("jkt", jkt)));
  }

  private static String bearerToken() {
    return token(builder -> builder);
  }

  private static String token(java.util.function.UnaryOperator<JWTClaimsSet.Builder> customizer) {
    var claims = new JWTClaimsSet.Builder()
        .issuer(issuer.toString())
        .subject("https://wallet.example.com")
        .claim("client_id", "wallet")
        .claim("scope", "payments")
        .issueTime(Date.from(now.minusSeconds(60)))
        .expirationTime(Date.from(now.plusSeconds(60)));
    var jwt = new SignedJWT(
        new JWSHeader.Builder(JWSAlgorithm.RS256).type(new JOSEObjectType("at+jwt")).keyID(signingKey.getKeyID()).build(),
        customizer.apply(claims).build()
    );
    try {
      jwt.sign(new RSASSASigner(signingKey));
    } catch (JOSEException e) {
      throw new IllegalStateException(e);
    }
    return jwt.serialize();
  }

  private static RSAKey signingKey() {
    try {
      return new RSAKeyGenerator(2048).keyID("key-1").generate();
    } catch (JOSEException e) {
      throw new IllegalStateException(e);
    }
  }

}
