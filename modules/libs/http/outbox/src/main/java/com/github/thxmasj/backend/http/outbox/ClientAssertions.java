package com.github.thxmasj.backend.http.outbox;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSSigner;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.net.URI;
import java.security.KeyFactory;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.RSAPrivateKey;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.PKCS8EncodedKeySpec;
import java.text.ParseException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.UUID;

/// The client assertions of `private_key_jwt`, RFC 7523 section 2.2 as updated by RFC 10070: a new JWT for each token
/// request, signed with the private key of the client, of the explicit type `client-authentication+jwt` or another
/// `typ`, or none, for a provider that requires that, with the
/// client id as `iss` and `sub`, the audience, a new `jti`, the `iat` and an `exp` [#lifetime] later. Signed with
/// the JDK's own cryptography, by Nimbus.
final class ClientAssertions {

  /// The `client_assertion_type` of a JWT, RFC 7523 section 2.2
  static final String Type = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer";
  /// The explicit type of a client assertion, RFC 10070 section 4, its `typ` by default
  static final String ExplicitType = "client-authentication+jwt";
  /// How long an assertion is valid, which is long enough for clocks that differ a little, and short enough that a
  /// stolen one is of little use
  private static final Duration lifetime = Duration.ofSeconds(60);
  private static final List<JWSAlgorithm> algorithms = List.of(JWSAlgorithm.RS256, JWSAlgorithm.PS256, JWSAlgorithm.ES256);

  private final String clientId;
  private final String audience;
  private final JWSSigner signer;
  private final JWSHeader header;
  private final Clock clock;

  private ClientAssertions(String clientId, URI audience, JWSSigner signer, JWSAlgorithm algorithm, String keyId, String type, Clock clock) {
    this.clientId = clientId;
    this.audience = audience.toString();
    this.signer = signer;
    this.header = new JWSHeader.Builder(algorithm).type(type != null ? new JOSEObjectType(type) : null).keyID(keyId).build();
    this.clock = clock;
  }

  /// Assertions signed with the private key of a JWK, by its `alg`, or by RS256 for an RSA key and ES256 for an EC key
  /// of P-256 if it has none, and with its `kid`, if it has one
  ///
  /// @throws IllegalArgumentException if the JWK is not a private RSA key, or EC key of P-256, of one of the algorithms
  static ClientAssertions ofJwk(String clientId, String jwk, URI audience, String type, Clock clock) {
    JWK key;
    try {
      key = JWK.parse(jwk);
    } catch (ParseException e) {
      throw new IllegalArgumentException("The private key of the client is not a JWK: " + e.getMessage(), e);
    }
    if (!key.isPrivate())
      throw new IllegalArgumentException("The JWK of the client has no private key");
    JWSAlgorithm algorithm = key.getAlgorithm() != null ? JWSAlgorithm.parse(key.getAlgorithm().getName())
        : key instanceof ECKey ? JWSAlgorithm.ES256 : JWSAlgorithm.RS256;
    try {
      return new ClientAssertions(clientId, audience, signer(key, algorithm), algorithm, key.getKeyID(), type, clock);
    } catch (JOSEException e) {
      throw new IllegalArgumentException("The JWK of the client can't sign: " + e.getMessage(), e);
    }
  }

  /// Assertions signed with a private key in PEM, PKCS #8 (`-----BEGIN PRIVATE KEY-----`), by RS256 for an RSA key and
  /// ES256 for an EC key of P-256
  ///
  /// @param keyId the `kid` of the key, or null for none
  /// @param type  the `typ` of the assertions, or null for none
  /// @throws IllegalArgumentException if the PEM is not a private RSA key or EC key of P-256 in PKCS #8
  static ClientAssertions ofPem(String clientId, String pem, String keyId, URI audience, String type, Clock clock) {
    PrivateKey key = privateKey(pem);
    try {
      return switch (key) {
        case RSAPrivateKey rsa -> new ClientAssertions(clientId, audience, new RSASSASigner(rsa), JWSAlgorithm.RS256, keyId, type, clock);
        case ECPrivateKey ec when Curve.P_256.equals(Curve.forECParameterSpec(ec.getParams())) ->
            new ClientAssertions(clientId, audience, new ECDSASigner(ec), JWSAlgorithm.ES256, keyId, type, clock);
        default -> throw new IllegalArgumentException("The private key of the client is not an RSA key or an EC key of P-256");
      };
    } catch (JOSEException e) {
      throw new IllegalArgumentException("The private key of the client can't sign: " + e.getMessage(), e);
    }
  }

  private static JWSSigner signer(JWK key, JWSAlgorithm algorithm) throws JOSEException {
    if (!algorithms.contains(algorithm))
      throw new IllegalArgumentException("The JWK of the client is for " + algorithm + ", not one of " + algorithms);
    if (key instanceof RSAKey rsa && !algorithm.equals(JWSAlgorithm.ES256))
      return new RSASSASigner(rsa);
    if (key instanceof ECKey ec && algorithm.equals(JWSAlgorithm.ES256) && Curve.P_256.equals(ec.getCurve()))
      return new ECDSASigner(ec);
    throw new IllegalArgumentException("The JWK of the client is not an RSA key, or an EC key of P-256, of " + algorithm);
  }

  /// The private key of a PEM in PKCS #8, RSA or EC
  private static PrivateKey privateKey(String pem) {
    String begin = "-----BEGIN PRIVATE KEY-----", end = "-----END PRIVATE KEY-----";
    int from = pem.indexOf(begin), to = pem.indexOf(end);
    if (from < 0 || to < from)
      throw new IllegalArgumentException("The private key of the client is not a PEM of PKCS #8, " + begin);
    byte[] der;
    try {
      der = Base64.getMimeDecoder().decode(pem.substring(from + begin.length(), to));
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("The private key of the client is not valid base64", e);
    }
    for (String algorithm : List.of("RSA", "EC")) {
      try {
        return KeyFactory.getInstance(algorithm).generatePrivate(new PKCS8EncodedKeySpec(der));
      } catch (InvalidKeySpecException _) {
        // Of another algorithm
      } catch (NoSuchAlgorithmException e) {
        throw new IllegalStateException(e);
      }
    }
    throw new IllegalArgumentException("The private key of the client is not an RSA or EC key");
  }

  /// A new assertion, for one token request
  String next() {
    Instant now = clock.instant();
    var claims = new JWTClaimsSet.Builder()
        .issuer(clientId)
        .subject(clientId)
        .audience(audience)
        .jwtID(UUID.randomUUID().toString())
        .issueTime(Date.from(now))
        .expirationTime(Date.from(now.plus(lifetime)))
        .build();
    var jwt = new SignedJWT(header, claims);
    try {
      jwt.sign(signer);
    } catch (JOSEException e) {
      throw new IllegalStateException("Could not sign the client assertion", e);
    }
    return jwt.serialize();
  }

}
