package com.github.thxmasj.backend.http.inbox;

import static com.github.thxmasj.backend.http.inbox.TestProofs.claims;
import static com.github.thxmasj.backend.http.inbox.TestProofs.ecKey;
import static com.github.thxmasj.backend.http.inbox.TestProofs.proof;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.thxmasj.backend.core.Validated;
import com.github.thxmasj.backend.http.Headers;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpRequest.Method;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jwt.SignedJWT;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

public class DPoPProofsTest {

  private static final Instant now = Instant.parse("2026-12-14T12:00:00Z");
  private static final ECKey key = ecKey();
  private static final String url = "https://api.example.com/orders/1";
  private static final HttpRequest<Void> request = new HttpRequest<>(Method.POST, URI.create("/orders/1?page=2"), Headers.of(), null);

  private final DPoPProofs proofs = new DPoPProofs(URI.create("https://api.example.com"), Clock.fixed(now, ZoneOffset.UTC));

  private Validated<DPoPProofs.Proof> verify(String proof) {
    return proofs.verify(proof, request, null);
  }

  @Test
  public void validProofGivesTheThumbprintOfItsKeyAndItsJti() {
    var claims = claims("POST", url, now);
    var verified = verify(proof(key, claims));

    assertThat(verified.isValid()).isTrue();
    assertThat(verified.validValue().jkt()).isEqualTo(TestProofs.thumbprint(key));
    assertThat(verified.validValue().jti()).isEqualTo(claims.build().getJWTID());
    assertThat(verified.validValue().id()).isEqualTo(TestProofs.thumbprint(key) + " " + claims.build().getJWTID());
  }

  @Test
  public void proofSignedWithRsaIsValid() {
    assertThat(verify(proof(TestProofs.rsaKey(2048), claims("POST", url, now))).isValid()).isTrue();
  }

  @Test
  public void proofWithoutItsTypeIsInvalid() {
    assertThat(verify(proof(key, claims("POST", url, now), h -> h.type(JOSEObjectType.JWT))).invalidReason())
        .isEqualTo("The typ of the DPoP proof is not dpop+jwt");
  }

  /// A media type without a `/` is the same as with `application/` in front, and media types ignore case, RFC 7515
  /// section 4.1.9
  @Test
  public void proofOfTheTypeWithApplicationOrInAnotherCaseIsValid() {
    assertThat(verify(proof(key, claims("POST", url, now), h -> h.type(new JOSEObjectType("application/dpop+jwt")))).isValid()).isTrue();
    assertThat(verify(proof(key, claims("POST", url, now), h -> h.type(new JOSEObjectType("DPoP+JWT")))).isValid()).isTrue();
    assertThat(verify(proof(key, claims("POST", url, now), h -> h.type(new JOSEObjectType("application/jwt")))).isInvalid()).isTrue();
  }

  @Test
  public void proofOfAnotherAlgorithmIsInvalid() throws JOSEException {
    var jwt = new SignedJWT(
        new JWSHeader.Builder(JWSAlgorithm.HS256).type(new JOSEObjectType(DPoPProofs.Type)).jwk(key.toPublicJWK()).build(),
        claims("POST", url, now).build()
    );
    jwt.sign(new MACSigner(new byte[32]));
    assertThat(verify(jwt.serialize()).invalidReason()).isEqualTo("The DPoP proof is not signed with one of RS256, PS256, ES256");
  }

  @Test
  public void proofWithoutPublicKeyOrWithPrivateKeyIsInvalid() throws JOSEException {
    var withoutKey = new SignedJWT(
        new JWSHeader.Builder(JWSAlgorithm.ES256).type(new JOSEObjectType(DPoPProofs.Type)).build(),
        claims("POST", url, now).build()
    );
    withoutKey.sign(new ECDSASigner(key));
    assertThat(verify(withoutKey.serialize()).invalidReason()).isEqualTo("The DPoP proof has no jwk");
    // Nimbus refuses to put a private key in a header, so the header is made by hand
    String header = com.nimbusds.jose.util.Base64URL.encode(
        "{\"typ\":\"dpop+jwt\",\"alg\":\"ES256\",\"jwk\":" + key.toJSONString() + "}"
    ).toString();
    String payload = com.nimbusds.jose.util.Base64URL.encode(claims("POST", url, now).build().toString()).toString();
    // Nimbus refuses to parse a header with a private key, so the proof is refused as malformed, or for the private
    // parts if a later version parses it
    assertThat(verify(header + "." + payload + ".c2lnbmF0dXJl").isInvalid()).isTrue();
  }

  @Test
  public void proofOfTooSmallRsaKeyIsInvalid() {
    assertThat(verify(proof(TestProofs.rsaKey(1024), claims("POST", url, now))).invalidReason())
        .isEqualTo("The RSA key of the DPoP proof is not of 2048 to 4096 bits");
  }

  @Test
  public void proofOfEcKeyOfAnotherCurveIsInvalid() throws JOSEException {
    ECKey p384 = new ECKeyGenerator(Curve.P_384).generate();
    // Signed with ES256 by a key of P-384, which Nimbus can't do, so the key is in the header of a proof of P-256
    var jwt = new SignedJWT(
        new JWSHeader.Builder(JWSAlgorithm.ES256).type(new JOSEObjectType(DPoPProofs.Type)).jwk(p384.toPublicJWK()).build(),
        claims("POST", url, now).build()
    );
    jwt.sign(new ECDSASigner(key));
    assertThat(verify(jwt.serialize()).invalidReason()).isEqualTo("The EC key of the DPoP proof is not of the curve P-256");
  }

  @Test
  public void proofNotSignedByItsKeyIsInvalid() throws JOSEException {
    var jwt = new SignedJWT(
        new JWSHeader.Builder(JWSAlgorithm.ES256).type(new JOSEObjectType(DPoPProofs.Type)).jwk(ecKey().toPublicJWK()).build(),
        claims("POST", url, now).build()
    );
    jwt.sign(new ECDSASigner(key));
    assertThat(verify(jwt.serialize()).invalidReason()).isEqualTo("The DPoP proof is not signed by its jwk");
  }

  @Test
  public void proofOfAnotherMethodIsInvalid() {
    assertThat(verify(proof(key, claims("GET", url, now))).invalidReason())
        .isEqualTo("The htm of the DPoP proof is not the method of the request");
    assertThat(verify(proof(key, claims("post", url, now))).isInvalid()).isTrue();
  }

  @Test
  public void proofOfAnotherUrlIsInvalid() {
    assertThat(verify(proof(key, claims("POST", "https://other.example.com/orders/1", now))).invalidReason())
        .isEqualTo("The htu of the DPoP proof is not the URL of the request");
    assertThat(verify(proof(key, claims("POST", "https://api.example.com/orders/2", now))).isInvalid()).isTrue();
    assertThat(verify(proof(key, claims("POST", "http://api.example.com/orders/1", now))).isInvalid()).isTrue();
    assertThat(verify(proof(key, claims("POST", "not a url", now))).isInvalid()).isTrue();
    assertThat(verify(proof(key, claims("POST", "https://attacker@api.example.com/orders/1", now))).isInvalid()).isTrue();
  }

  /// RFC 9449 section 4.3 compares the URLs without query and fragment, after syntax-based normalization
  @Test
  public void urlIsComparedWithoutQueryAndFragmentAndNormalized() {
    assertThat(verify(proof(key, claims("POST", url + "?page=3#top", now))).isValid()).isTrue();
    assertThat(verify(proof(key, claims("POST", "HTTPS://API.example.com:443/orders/1", now))).isValid()).isTrue();
    // The path is normalized too: unreserved characters decoded, and dot segments removed
    assertThat(verify(proof(key, claims("POST", "https://api.example.com/%6Frders/1", now))).isValid()).isTrue();
    assertThat(verify(proof(key, claims("POST", "https://api.example.com/orders/./1", now))).isValid()).isTrue();
    assertThat(verify(proof(key, claims("POST", "https://api.example.com/items/../orders/1", now))).isValid()).isTrue();
  }

  /// RFC 3986 section 6.2.2: percent-encodings in upper case, unreserved characters decoded, dot segments removed
  @Test
  public void pathIsNormalized() {
    assertThat(DPoPProofs.normalizedPath("/items/a%2fb")).isEqualTo("/items/a%2Fb");
    assertThat(DPoPProofs.normalizedPath("/items/%7Ealice")).isEqualTo("/items/~alice");
    assertThat(DPoPProofs.normalizedPath("/items/%41%2D%5f")).isEqualTo("/items/A-_");
    assertThat(DPoPProofs.normalizedPath("/a/b/c/./../../g")).isEqualTo("/a/g");
    assertThat(DPoPProofs.normalizedPath("/../a")).isEqualTo("/a");
    assertThat(DPoPProofs.normalizedPath("/a/b/..")).isEqualTo("/a/");
    assertThat(DPoPProofs.normalizedPath("/a/%2E%2E/b")).isEqualTo("/b");
    assertThat(DPoPProofs.normalizedPath("/a%")).isEqualTo("/a%");
  }

  /// The URL the client calls is the base URL with the path of the request, which is the same behind a proxy
  @Test
  public void urlIsTheBaseUrlWithThePathOfTheRequest() {
    var behindProxy = new DPoPProofs(URI.create("https://example.com/api/"), Clock.fixed(now, ZoneOffset.UTC));
    assertThat(behindProxy.verify(proof(key, claims("POST", "https://example.com/api/orders/1", now)), request, null).isValid()).isTrue();
    assertThat(behindProxy.verify(proof(key, claims("POST", url, now)), request, null).isInvalid()).isTrue();
  }

  @Test
  public void baseUrlMustBeAnAbsoluteHttpUrl() {
    assertThatThrownBy(() -> new DPoPProofs(URI.create("/api"), Clock.systemUTC())).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new DPoPProofs(URI.create("ftp://example.com"), Clock.systemUTC())).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new DPoPProofs(URI.create("https://example.com?a=b"), Clock.systemUTC())).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  public void proofIssuedTooLongAgoOrInTheFutureIsInvalid() {
    assertThat(verify(proof(key, claims("POST", url, now.minus(DPoPProofs.maxAge).minus(DPoPProofs.clockSkew)))).isValid()).isTrue();
    assertThat(verify(proof(key, claims("POST", url, now.minus(DPoPProofs.maxAge).minus(DPoPProofs.clockSkew).minusSeconds(1)))).invalidReason())
        .isEqualTo("The DPoP proof was issued more than 60 seconds ago");
    assertThat(verify(proof(key, claims("POST", url, now.plus(DPoPProofs.clockSkew)))).isValid()).isTrue();
    assertThat(verify(proof(key, claims("POST", url, now.plus(DPoPProofs.clockSkew).plusSeconds(1)))).invalidReason())
        .isEqualTo("The DPoP proof is issued in the future");
    assertThat(verify(proof(key, claims("POST", url, now).issueTime(null))).invalidReason()).isEqualTo("The DPoP proof has no iat");
  }

  @Test
  public void proofWithoutJtiOrWithTooLongJtiIsInvalid() {
    assertThat(verify(proof(key, claims("POST", url, now).jwtID(null))).invalidReason())
        .isEqualTo("The jti of the DPoP proof is missing or longer than 200 characters");
    assertThat(verify(proof(key, claims("POST", url, now).jwtID("x".repeat(201)))).isInvalid()).isTrue();
  }

  @Test
  public void proofWithAccessTokenNeedsItsHash() {
    String token = "an-access-token";
    assertThat(proofs.verify(proof(key, claims("POST", url, now).claim("ath", TestProofs.ath(token))), request, token).isValid()).isTrue();
    assertThat(proofs.verify(proof(key, claims("POST", url, now)), request, token).invalidReason()).isEqualTo("The DPoP proof has no ath");
    assertThat(proofs.verify(proof(key, claims("POST", url, now).claim("ath", TestProofs.ath("other"))), request, token).invalidReason())
        .isEqualTo("The ath of the DPoP proof is not the hash of the access token");
  }

  @Test
  public void missingOrMalformedProofIsInvalid() {
    assertThat(verify(null).invalidReason()).isEqualTo("The DPoP proof is missing");
    assertThat(verify("not a jwt").invalidReason()).isEqualTo("The DPoP proof is not a signed JWT");
  }
}
