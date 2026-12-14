package com.github.thxmasj.backend.http.outbox;

import static java.nio.charset.StandardCharsets.US_ASCII;

import com.github.thxmasj.backend.http.HttpRequest.Method;
import com.github.thxmasj.backend.http.HttpResponse;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSSigner;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jose.util.Base64URL;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.net.URI;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.Date;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/// The key pair a client proves that it holds by DPoP, RFC 9449, generated when it is created: an EC key of P-256,
/// signing with ES256. It makes a new proof for each request, and keeps the nonce each server gave last, section 8 and
/// 9, for its next proofs to that server. Signed with the JDK's own cryptography, by Nimbus.
final class DPoPKey {

  private static final JOSEObjectType Type = new JOSEObjectType("dpop+jwt");
  /// The error of a token endpoint, in the body, or of a resource server, in the `WWW-Authenticate` header, which asks
  /// for a proof with its nonce
  private static final Pattern useNonceError = Pattern.compile("\"error\"\\s*:\\s*\"use_dpop_nonce\"");
  private static final Pattern useNonceChallenge = Pattern.compile("(?i)^\\s*DPoP\\b.*\\berror\\s*=\\s*\"use_dpop_nonce\"");

  private final JWSSigner signer;
  private final JWSHeader header;
  private final Clock clock;
  /// The nonce each server gave last, by the origin of its URL
  private final Map<String, String> nonces = new ConcurrentHashMap<>();

  DPoPKey(Clock clock) {
    ECKey key;
    try {
      key = new ECKeyGenerator(Curve.P_256).generate();
      this.signer = new ECDSASigner(key);
    } catch (JOSEException e) {
      throw new IllegalStateException("Could not generate the key of the DPoP proofs", e);
    }
    this.header = new JWSHeader.Builder(JWSAlgorithm.ES256).type(Type).jwk(key.toPublicJWK()).build();
    this.clock = clock;
  }

  /// A new proof for a request, with the nonce the server gave last, if any
  ///
  /// @param accessToken the access token the request is sent with, whose hash is the `ath`, or null for a request
  ///                    without one, e.g. to the token endpoint
  String proof(Method method, URI url, String accessToken) {
    var claims = new JWTClaimsSet.Builder()
        .jwtID(UUID.randomUUID().toString())
        .claim("htm", method.name())
        .claim("htu", htu(url))
        .issueTime(Date.from(clock.instant()));
    if (accessToken != null)
      claims.claim("ath", hash(accessToken));
    String nonce = nonces.get(origin(url));
    if (nonce != null)
      claims.claim("nonce", nonce);
    var jwt = new SignedJWT(header, claims.build());
    try {
      jwt.sign(signer);
    } catch (JOSEException e) {
      throw new IllegalStateException("Could not sign the DPoP proof", e);
    }
    return jwt.serialize();
  }

  /// Keeps the nonce of the response, if it has one, for the next proofs to its server, and tells whether the response
  /// refuses the request for want of it, so that it is to be sent again with a new proof: a token endpoint's 400 with
  /// the error `use_dpop_nonce`, section 8, or a resource server's 401 with that error in its `DPoP` challenge,
  /// section 9
  boolean nonceRequired(URI url, HttpResponse<byte[]> response) {
    var nonce = response.headers().firstValue("DPoP-Nonce").filter(n -> !n.isBlank());
    if (nonce.isEmpty())
      return false;
    nonces.put(origin(url), nonce.get().trim());
    return switch (response.statusCode()) {
      case 400 -> response.body() != null && useNonceError.matcher(new String(response.body(), US_ASCII)).find();
      case 401 -> response.headers().allValues("WWW-Authenticate").stream().anyMatch(c -> useNonceChallenge.matcher(c).find());
      default -> false;
    };
  }

  /// The `htu` of a request, its URL without query and fragment, RFC 9449 section 4.2
  private static String htu(URI url) {
    String path = url.getRawPath() == null || url.getRawPath().isEmpty() ? "/" : url.getRawPath();
    return url.getScheme() + "://" + url.getRawAuthority() + path;
  }

  /// The server a nonce is of, as the origin of its URL
  private static String origin(URI url) {
    return url.getScheme().toLowerCase(Locale.ROOT) + "://" + url.getRawAuthority().toLowerCase(Locale.ROOT);
  }

  /// The `ath` of an access token, the base64url-encoded SHA-256 hash of its ASCII encoding, RFC 9449 section 4.2
  private static String hash(String accessToken) {
    try {
      return Base64URL.encode(MessageDigest.getInstance("SHA-256").digest(accessToken.getBytes(US_ASCII))).toString();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

}
