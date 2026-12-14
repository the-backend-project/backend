package com.github.thxmasj.backend.http.outbox;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jose.JWSVerifier;
import com.nimbusds.jose.crypto.ECDSAVerifier;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.util.Base64URL;
import com.nimbusds.jwt.SignedJWT;
import java.net.URLDecoder;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;

/// Reads and verifies the JWTs the tests see the clients send
final class TestJwts {

  private TestJwts() {}

  /// A DPoP proof, verified with the key in its header, as a server does
  static SignedJWT proof(String proof) throws Exception {
    var jwt = SignedJWT.parse(proof);
    assertThat(jwt.getHeader().getType().getType()).isEqualTo("dpop+jwt");
    JWK key = jwt.getHeader().getJWK();
    assertThat(key.isPrivate()).isFalse();
    assertThat(jwt.verify(verifier(key))).isTrue();
    return jwt;
  }

  /// A JWT, verified with the public key of the key
  static SignedJWT verified(String jwt, JWK key) throws Exception {
    var signed = SignedJWT.parse(jwt);
    assertThat(signed.verify(verifier(key.toPublicJWK()))).isTrue();
    return signed;
  }

  static String thumbprint(SignedJWT proof) throws Exception {
    return proof.getHeader().getJWK().computeThumbprint().toString();
  }

  /// The `ath` of an access token
  static String ath(String accessToken) throws Exception {
    return Base64URL.encode(MessageDigest.getInstance("SHA-256").digest(accessToken.getBytes(US_ASCII))).toString();
  }

  /// The fields of a form
  static Map<String, String> form(byte[] body) {
    var fields = new HashMap<String, String>();
    for (String field : new String(body, UTF_8).split("&")) {
      String[] nameAndValue = field.split("=", 2);
      fields.put(URLDecoder.decode(nameAndValue[0], UTF_8), URLDecoder.decode(nameAndValue[1], UTF_8));
    }
    return fields;
  }

  private static JWSVerifier verifier(JWK key) throws Exception {
    return key instanceof RSAKey rsa ? new RSASSAVerifier(rsa) : new ECDSAVerifier((ECKey) key);
  }

}
