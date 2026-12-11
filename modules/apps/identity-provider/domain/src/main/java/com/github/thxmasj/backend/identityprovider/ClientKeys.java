package com.github.thxmasj.backend.identityprovider;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSVerifier;
import com.nimbusds.jose.crypto.ECDSAVerifier;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.SignedJWT;
import java.text.ParseException;
import java.util.List;

/// The public keys a client of `private_key_jwt` registers, and the signatures of its client assertions made with
/// them. A client signs with RS256, PS256 or ES256, with RSA keys of at least 2048 bits or EC keys of the curve P-256.
final class ClientKeys {

  /// The algorithms a client may sign its client assertions with
  static final List<JWSAlgorithm> algorithms = Clients.assertionSigningAlgorithms.stream().map(JWSAlgorithm::parse).toList();

  /// The most keys a client may register, enough to rotate them
  static final int maxKeys = 10;

  private ClientKeys() {}

  /// Whether the JWT is signed by one of the keys, with an algorithm of [#algorithms]. The key is the one of the key id
  /// of the JWT, or each key which fits the algorithm if the JWT has none.
  static boolean verifies(String jwt, String jwks) {
    if (jwt == null || jwks == null)
      return false;
    try {
      SignedJWT signed = SignedJWT.parse(jwt);
      JWSAlgorithm algorithm = signed.getHeader().getAlgorithm();
      if (!algorithms.contains(algorithm))
        return false;
      String keyId = signed.getHeader().getKeyID();
      for (JWK key : JWKSet.parse(jwks).getKeys()) {
        if (keyId != null && !keyId.equals(key.getKeyID()))
          continue;
        JWSVerifier verifier = verifier(key, algorithm);
        if (verifier != null && signed.verify(verifier))
          return true;
      }
      return false;
    } catch (ParseException | JOSEException e) {
      return false;
    }
  }

  /// The verifier of signatures of the algorithm with the key, or null if the key isn't for the algorithm
  private static JWSVerifier verifier(JWK key, JWSAlgorithm algorithm) throws JOSEException {
    if (key.getAlgorithm() != null && !key.getAlgorithm().equals(algorithm))
      return null;
    if (key.getKeyUse() != null && !KeyUse.SIGNATURE.equals(key.getKeyUse()))
      return null;
    if (key instanceof RSAKey rsa && !algorithm.equals(JWSAlgorithm.ES256))
      return new RSASSAVerifier(rsa);
    if (key instanceof ECKey ec && algorithm.equals(JWSAlgorithm.ES256) && Curve.P_256.equals(ec.getCurve()))
      return new ECDSAVerifier(ec);
    return null;
  }

  /// The public keys of a JWK set a client registers: at most [#maxKeys] public RSA keys of at least 2048 bits or EC
  /// keys of P-256, for signing, with key ids which are unique if there are several keys
  ///
  /// @return the JWK set of the public keys, without other members, or null if it isn't valid
  static String validated(String jwks) {
    JWKSet set;
    try {
      set = JWKSet.parse(jwks);
    } catch (ParseException e) {
      return null;
    }
    List<JWK> keys = set.getKeys();
    if (keys.isEmpty() || keys.size() > maxKeys)
      return null;
    if (keys.size() > 1 && keys.stream().map(JWK::getKeyID).anyMatch(id -> id == null))
      return null;
    if (keys.stream().map(JWK::getKeyID).filter(id -> id != null).distinct().count() != keys.stream().map(JWK::getKeyID).filter(id -> id != null).count())
      return null;
    for (JWK key : keys) {
      if (key.isPrivate())
        return null;
      if (key.getKeyUse() != null && !KeyUse.SIGNATURE.equals(key.getKeyUse()))
        return null;
      if (key.getAlgorithm() != null && !algorithms.contains(JWSAlgorithm.parse(key.getAlgorithm().getName())))
        return null;
      boolean valid = key instanceof RSAKey rsa && rsa.size() >= 2048
          || key instanceof ECKey ec && Curve.P_256.equals(ec.getCurve());
      if (!valid)
        return null;
    }
    return new JWKSet(keys).toString(true);
  }

}
