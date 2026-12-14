package com.github.thxmasj.backend.http.inbox;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;
import java.util.function.UnaryOperator;

/// Keys of clients, and the DPoP proofs they make, for the tests
final class TestProofs {

  private TestProofs() {}

  static ECKey ecKey() {
    try {
      return new ECKeyGenerator(Curve.P_256).generate();
    } catch (JOSEException e) {
      throw new IllegalStateException(e);
    }
  }

  static RSAKey rsaKey(int bits) {
    try {
      return new RSAKeyGenerator(bits, true).generate();
    } catch (JOSEException e) {
      throw new IllegalStateException(e);
    }
  }

  static String thumbprint(JWK key) {
    try {
      return key.computeThumbprint("SHA-256").toString();
    } catch (JOSEException e) {
      throw new IllegalStateException(e);
    }
  }

  /// The claims of a proof of the request, issued at the time, with a new `jti`
  static JWTClaimsSet.Builder claims(String method, String url, Instant issuedAt) {
    return new JWTClaimsSet.Builder()
        .jwtID(UUID.randomUUID().toString())
        .claim("htm", method)
        .claim("htu", url)
        .issueTime(Date.from(issuedAt));
  }

  /// A proof signed with the key, ES256 for an EC key and RS256 for an RSA key, with its public key in the header
  static String proof(JWK key, JWTClaimsSet.Builder claims) {
    return proof(key, claims, header -> header);
  }

  static String proof(JWK key, JWTClaimsSet.Builder claims, UnaryOperator<JWSHeader.Builder> header) {
    JWSAlgorithm algorithm = key instanceof ECKey ? JWSAlgorithm.ES256 : JWSAlgorithm.RS256;
    var builder = new JWSHeader.Builder(algorithm).type(new JOSEObjectType(DPoPProofs.Type)).jwk(key.toPublicJWK());
    var jwt = new SignedJWT(header.apply(builder).build(), claims.build());
    try {
      // Weak RSA keys are signed with too, to show that they are refused
      jwt.sign(key instanceof ECKey ec ?
          new ECDSASigner(ec) :
          new RSASSASigner(((RSAKey) key).toPrivateKey(), java.util.Set.of(com.nimbusds.jose.crypto.opts.AllowWeakRSAKey.getInstance())));
    } catch (JOSEException e) {
      throw new IllegalStateException(e);
    }
    return jwt.serialize();
  }

  /// The `ath` of the access token
  static String ath(String accessToken) {
    return DPoPProofs.hash(accessToken);
  }
}
