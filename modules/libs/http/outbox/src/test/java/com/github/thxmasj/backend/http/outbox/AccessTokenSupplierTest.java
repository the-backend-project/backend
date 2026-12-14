package com.github.thxmasj.backend.http.outbox;

import static com.github.thxmasj.backend.http.outbox.TestJwts.ath;
import static com.github.thxmasj.backend.http.outbox.TestJwts.form;
import static com.github.thxmasj.backend.http.outbox.TestJwts.proof;
import static com.github.thxmasj.backend.http.outbox.TestJwts.thumbprint;
import static com.github.thxmasj.backend.http.outbox.TestJwts.verified;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.thxmasj.backend.http.Headers;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpRequest.Method;
import com.github.thxmasj.backend.http.HttpResponse;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.SignedJWT;
import java.net.ConnectException;
import java.net.URI;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

public class AccessTokenSupplierTest {

  private static final URI tokenEndpoint = URI.create("https://idp.example.com/token");
  private static final URI issuer = URI.create("https://idp.example.com");

  @Test
  public void schedulerThreadDoesNotKeepJvmAliveAndStopsOnClose() throws Exception {
    var fetchThread = new CompletableFuture<Thread>();
    HttpClient unreachable = (_, _) -> {
      fetchThread.complete(Thread.currentThread());
      return Mono.error(new ConnectException("Connection refused"));
    };
    Thread thread;
    try (var _ = new AccessTokenSupplier.Builder(unreachable, URI.create("http://localhost/token"))
        .clientCredentials("id", "secret")
        .build()) {
      thread = fetchThread.get(5, TimeUnit.SECONDS);
      assertThat(thread.isDaemon()).isTrue();
      assertThat(thread.getName()).isEqualTo("access-token-supplier");
      // The failed fetch is to be retried in a few seconds, which the thread ends up waiting for
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (thread.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline)
        Thread.sleep(1);
      assertThat(thread.getState()).isEqualTo(Thread.State.TIMED_WAITING);
    }
    // Well before the retry
    assertThat(thread.join(Duration.ofSeconds(1))).isTrue();
  }

  // Client authentication

  @Test
  public void clientWithSecretAuthenticatesByHttpBasic() {
    var endpoint = new TokenEndpoint(token("Bearer", 3600));
    try (var supplier = new AccessTokenSupplier.Builder(endpoint, tokenEndpoint)
        .clientCredentials("orders", "s3cret")
        .scopes(List.of("a", "b"))
        .build()) {
      assertThat(supplier.get()).isEqualTo("t0ken");
    }
    var request = endpoint.requests.getFirst();
    assertThat(request.method()).isEqualTo(Method.POST);
    assertThat(request.headers().firstValue("Authorization")).hasValue("Basic " + Base64.getEncoder().encodeToString("orders:s3cret".getBytes(UTF_8)));
    assertThat(request.headers().firstValue("Content-Type")).hasValue("application/x-www-form-urlencoded");
    assertThat(request.headers().contains("DPoP")).isFalse();
    assertThat(form(request.body())).isEqualTo(Map.of("grant_type", "client_credentials", "scope", "a b"));
  }

  /// Each token request has a new assertion, here signed with an RSA key of a JWK by its algorithm, PS256
  @Test
  public void clientOfPrivateKeyJwtSignsANewAssertionForEachTokenRequest() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("2026-12").algorithm(JWSAlgorithm.PS256).generate();
    // Expires in 11 s, so it is fetched again after 1 s
    var endpoint = new TokenEndpoint(token("Bearer", 11), token("Bearer", 3600));
    try (var supplier = new AccessTokenSupplier.Builder(endpoint, tokenEndpoint)
        .privateKeyJwt("journal", key.toJSONString(), issuer)
        .scopes(List.of("journal:read"))
        .build()) {
      supplier.get();
      endpoint.await(2);
    }
    var assertions = new java.util.ArrayList<SignedJWT>();
    for (var request : endpoint.requests.subList(0, 2)) {
      assertThat(request.headers().contains("Authorization")).isFalse();
      Map<String, String> form = form(request.body());
      assertThat(form).containsEntry("grant_type", "client_credentials")
          .containsEntry("scope", "journal:read")
          .containsEntry("client_assertion_type", "urn:ietf:params:oauth:client-assertion-type:jwt-bearer")
          .doesNotContainKey("client_id");
      assertions.add(verified(form.get("client_assertion"), key));
    }
    for (SignedJWT assertion : assertions) {
      assertThat(assertion.getHeader().getAlgorithm()).isEqualTo(JWSAlgorithm.PS256);
      assertThat(assertion.getHeader().getKeyID()).isEqualTo("2026-12");
      assertThat(assertion.getHeader().getType().getType()).isEqualTo("client-authentication+jwt");
      var claims = assertion.getJWTClaimsSet();
      assertThat(claims.getIssuer()).isEqualTo("journal");
      assertThat(claims.getSubject()).isEqualTo("journal");
      assertThat(claims.getAudience()).containsExactly(issuer.toString());
      assertThat(Duration.between(claims.getIssueTime().toInstant(), claims.getExpirationTime().toInstant())).isEqualTo(Duration.ofSeconds(60));
    }
    assertThat(assertions.get(0).getJWTClaimsSet().getJWTID()).isNotEqualTo(assertions.get(1).getJWTClaimsSet().getJWTID());
  }

  /// An EC key in PEM signs by ES256, with the key id given, for the audience given, e.g. the token endpoint for a
  /// provider requiring that
  @Test
  public void clientOfPrivateKeyJwtSignsWithAPemKey() throws Exception {
    var generator = KeyPairGenerator.getInstance("EC");
    generator.initialize(new ECGenParameterSpec("secp256r1"));
    var keyPair = generator.generateKeyPair();
    String pem = "-----BEGIN PRIVATE KEY-----\n"
        + Base64.getMimeEncoder(64, "\n".getBytes(UTF_8)).encodeToString(keyPair.getPrivate().getEncoded())
        + "\n-----END PRIVATE KEY-----\n";
    var publicKey = new ECKey.Builder(Curve.P_256, (java.security.interfaces.ECPublicKey) keyPair.getPublic()).build();
    var endpoint = new TokenEndpoint(token("Bearer", 3600));
    try (var supplier = new AccessTokenSupplier.Builder(endpoint, tokenEndpoint)
        .privateKeyJwt("journal", pem, "ec-1", tokenEndpoint)
        .build()) {
      supplier.get();
    }
    SignedJWT assertion = verified(form(endpoint.requests.getFirst().body()).get("client_assertion"), publicKey);
    assertThat(assertion.getHeader().getAlgorithm()).isEqualTo(JWSAlgorithm.ES256);
    assertThat(assertion.getHeader().getKeyID()).isEqualTo("ec-1");
    assertThat(assertion.getJWTClaimsSet().getAudience()).containsExactly(tokenEndpoint.toString());
  }

  /// The typ of the assertions may be another than the explicit type, or none, for a provider that requires that,
  /// whether it is set before or after the key
  @Test
  public void assertionsHaveTheTypeGiven() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).generate();
    for (String type : java.util.Arrays.asList("JWT", null)) {
      var endpoint = new TokenEndpoint(token("Bearer", 3600));
      try (var supplier = new AccessTokenSupplier.Builder(endpoint, tokenEndpoint)
          .privateKeyJwt("journal", key.toJSONString(), tokenEndpoint)
          .assertionType(type)
          .build()) {
        supplier.get();
      }
      var header = verified(form(endpoint.requests.getFirst().body()).get("client_assertion"), key).getHeader();
      assertThat(header.getType() == null ? null : header.getType().getType()).isEqualTo(type);
    }
  }

  /// A token endpoint no DPoP proof can be made for is refused when the supplier is built
  @Test
  public void tokenEndpointWithoutHostIsRefusedForDPoP() {
    assertThatThrownBy(() -> new AccessTokenSupplier.Builder(new TokenEndpoint(), URI.create("/token")).clientCredentials("id", "s").dpop().build())
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  public void keyWhichCantSignAssertionsIsRefusedWhenGiven() throws Exception {
    RSAKey rsa = new RSAKeyGenerator(2048).generate();
    List<String> invalid = List.of(
        "not a JWK",
        rsa.toPublicJWK().toJSONString(),
        new RSAKey.Builder(rsa).algorithm(JWSAlgorithm.ES256).build().toJSONString(),
        new RSAKey.Builder(rsa).algorithm(JWSAlgorithm.RS512).build().toJSONString(),
        new ECKeyGenerator(Curve.P_384).generate().toJSONString(),
        new ECKeyGenerator(Curve.P_256).keyUse(KeyUse.SIGNATURE).algorithm(JWSAlgorithm.RS256).generate().toJSONString()
    );
    for (String jwk : invalid)
      assertThatThrownBy(() -> new AccessTokenSupplier.Builder(new TokenEndpoint(), tokenEndpoint).privateKeyJwt("journal", jwk, issuer))
          .as(jwk)
          .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new AccessTokenSupplier.Builder(new TokenEndpoint(), tokenEndpoint)
        .privateKeyJwt("journal", "-----BEGIN PRIVATE KEY-----\nAAAA\n-----END PRIVATE KEY-----", null, issuer))
        .isInstanceOf(IllegalArgumentException.class);
    // A missing audience, e.g. of an issuer not configured, is told by name
    assertThatThrownBy(() -> new AccessTokenSupplier.Builder(new TokenEndpoint(), tokenEndpoint).privateKeyJwt("journal", rsa.toJSONString(), null))
        .isInstanceOf(NullPointerException.class)
        .hasMessage("audience");
  }

  // DPoP

  /// The token request has a proof, and each request authorized with the token bound to its key a new one, of the
  /// method and URL of the request and the hash of the token, of the same key
  @Test
  public void tokenBoundByDPoPIsSentWithANewProofForEachRequest() throws Exception {
    var endpoint = new TokenEndpoint(token("DPoP", 3600));
    try (var supplier = new AccessTokenSupplier.Builder(endpoint, tokenEndpoint)
        .clientCredentials("orders", "s3cret")
        .dpop()
        .build()) {
      assertThat(supplier.dpop()).isTrue();
      URI resource = URI.create("https://api.example.com/payments/42?expand=all#top");
      Map<String, String> first = supplier.authorization(Method.PUT, resource, Duration.ofSeconds(5)).block();
      Map<String, String> second = supplier.authorization(Method.PUT, resource, Duration.ofSeconds(5)).block();

      SignedJWT tokenProof = proof(endpoint.requests.getFirst().headers().firstValue("DPoP").orElseThrow());
      assertThat(tokenProof.getJWTClaimsSet().getStringClaim("htm")).isEqualTo("POST");
      assertThat(tokenProof.getJWTClaimsSet().getStringClaim("htu")).isEqualTo(tokenEndpoint.toString());
      assertThat(tokenProof.getJWTClaimsSet().getClaim("ath")).isNull();
      assertThat(tokenProof.getJWTClaimsSet().getIssueTime()).isNotNull();
      assertThat(endpoint.requests.getFirst().headers().firstValue("Authorization")).hasValueSatisfying(v -> assertThat(v).startsWith("Basic "));
      for (var headers : List.of(first, second)) {
        assertThat(headers.get("Authorization")).isEqualTo("DPoP t0ken");
        SignedJWT proof = proof(headers.get("DPoP"));
        assertThat(proof.getJWTClaimsSet().getStringClaim("htm")).isEqualTo("PUT");
        assertThat(proof.getJWTClaimsSet().getStringClaim("htu")).isEqualTo("https://api.example.com/payments/42");
        assertThat(proof.getJWTClaimsSet().getStringClaim("ath")).isEqualTo(ath("t0ken"));
        assertThat(proof.getJWTClaimsSet().getClaim("nonce")).isNull();
        assertThat(thumbprint(proof)).isEqualTo(thumbprint(tokenProof));
      }
      assertThat(proof(first.get("DPoP")).getJWTClaimsSet().getJWTID())
          .isNotEqualTo(proof(second.get("DPoP")).getJWTClaimsSet().getJWTID())
          .isNotEqualTo(tokenProof.getJWTClaimsSet().getJWTID());
    }
  }

  /// The htu of a URL with user info, upper case and the default port is the URL a server normalizes it to, without
  /// the user info, which may hold a secret
  @Test
  public void htuIsTheUrlWithoutUserInfoAndNormalized() throws Exception {
    try (var supplier = new AccessTokenSupplier.Builder(new TokenEndpoint(token("DPoP", 3600)), tokenEndpoint)
        .clientCredentials("orders", "s3cret")
        .dpop()
        .build()) {
      String proof = supplier.authorization(Method.GET, URI.create("HTTPS://user:pa55word@API.example.com:443/Payments?x=1"), Duration.ofSeconds(5))
          .block().get("DPoP");
      assertThat(proof(proof).getJWTClaimsSet().getStringClaim("htu")).isEqualTo("https://api.example.com/Payments");
      assertThat(proof(proof).getPayload().toString()).doesNotContain("pa55word", "user");
      String otherPort = supplier.authorization(Method.GET, URI.create("http://api.example.com:8080"), Duration.ofSeconds(5)).block().get("DPoP");
      assertThat(proof(otherPort).getJWTClaimsSet().getStringClaim("htu")).isEqualTo("http://api.example.com:8080/");
    }
  }

  /// A token endpoint which ignores the proof gives a bearer token, which is sent as one
  @Test
  public void tokenNotBoundByTheTokenEndpointIsSentAsABearerToken() {
    var endpoint = new TokenEndpoint(token("Bearer", 3600));
    try (var supplier = new AccessTokenSupplier.Builder(endpoint, tokenEndpoint)
        .clientCredentials("orders", "s3cret")
        .dpop()
        .build()) {
      assertThat(supplier.authorization(Method.GET, URI.create("https://api.example.com/"), Duration.ofSeconds(5)).block())
          .isEqualTo(Map.of("Authorization", "Bearer t0ken"));
    }
  }

  /// A token request refused for want of a nonce is sent once more at once, with a new proof and assertion, and the
  /// nonce is kept for the next proofs to the token endpoint's server, but not for other servers
  @Test
  public void tokenRequestRefusedForWantOfANonceIsSentAgainWithIt() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).generate();
    var endpoint = new TokenEndpoint(useNonce("n0nce-1"), token("DPoP", 3600));
    try (var supplier = new AccessTokenSupplier.Builder(endpoint, tokenEndpoint)
        .privateKeyJwt("journal", key.toJSONString(), issuer)
        .dpop()
        .build()) {
      assertThat(supplier.get()).isEqualTo("t0ken");
      assertThat(endpoint.requests).hasSize(2);
      SignedJWT refused = proof(endpoint.requests.get(0).headers().firstValue("DPoP").orElseThrow());
      SignedJWT retried = proof(endpoint.requests.get(1).headers().firstValue("DPoP").orElseThrow());
      assertThat(refused.getJWTClaimsSet().getClaim("nonce")).isNull();
      assertThat(retried.getJWTClaimsSet().getStringClaim("nonce")).isEqualTo("n0nce-1");
      assertThat(form(endpoint.requests.get(0).body()).get("client_assertion"))
          .isNotEqualTo(form(endpoint.requests.get(1).body()).get("client_assertion"));
      // The same server, written with its default port
      String sameServer = supplier.authorization(Method.GET, URI.create("https://IDP.example.com:443/userinfo"), Duration.ZERO).block().get("DPoP");
      assertThat(proof(sameServer).getJWTClaimsSet().getStringClaim("nonce")).isEqualTo("n0nce-1");
      String otherServer = supplier.authorization(Method.GET, URI.create("https://api.example.com/"), Duration.ZERO).block().get("DPoP");
      assertThat(proof(otherServer).getJWTClaimsSet().getClaim("nonce")).isNull();
    }
  }

  /// A token endpoint asking for a nonce again is not asked once more, but after the delay of a failed fetch
  @Test
  public void tokenRequestIsSentAgainForANonceOnce() throws Exception {
    var endpoint = new TokenEndpoint(useNonce("n0nce-1"), useNonce("n0nce-2"), token("DPoP", 3600));
    try (var supplier = new AccessTokenSupplier.Builder(endpoint, tokenEndpoint)
        .clientCredentials("orders", "s3cret")
        .dpop()
        .build()) {
      assertThatThrownBy(() -> supplier.token(Duration.ofSeconds(1)).block()).isInstanceOf(AccessTokenSupplier.AccessFailed.class);
      assertThat(endpoint.requests).hasSize(2);
    }
  }

  /// A token response, of the type, valid for the seconds
  private static HttpResponse<byte[]> token(String type, int expiresIn) {
    return new HttpResponse<>(200, "OK", Headers.of("Content-Type", "application/json"),
        ("{\"access_token\":\"t0ken\",\"token_type\":\"" + type + "\",\"expires_in\":" + expiresIn + "}").getBytes(UTF_8));
  }

  /// The error of a token endpoint asking for a proof with the nonce, RFC 9449 section 8
  private static HttpResponse<byte[]> useNonce(String nonce) {
    return new HttpResponse<>(400, "Bad Request", Headers.of("Content-Type", "application/json", "DPoP-Nonce", nonce),
        "{\"error\": \"use_dpop_nonce\", \"error_description\": \"Authorization server requires nonce in DPoP proof\"}".getBytes(UTF_8));
  }

  /// A token endpoint which records the requests, and answers them with the responses in turn, and with the last one
  /// when they have run out
  private static final class TokenEndpoint implements HttpClient {

    final List<HttpRequest<byte[]>> requests = new CopyOnWriteArrayList<>();
    private final List<HttpResponse<byte[]>> responses;
    private final AtomicInteger next = new AtomicInteger();

    @SafeVarargs
    TokenEndpoint(HttpResponse<byte[]>... responses) {
      this.responses = List.of(responses);
    }

    @Override
    public Mono<HttpResponse<byte[]>> exchange(HttpRequest<byte[]> message, Duration maxWait) {
      requests.add(message);
      return Mono.just(responses.get(Math.min(next.getAndIncrement(), responses.size() - 1)));
    }

    /// Waits until the endpoint has had the requests
    void await(int count) throws InterruptedException {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (requests.size() < count && System.nanoTime() < deadline)
        Thread.sleep(10);
      assertThat(requests).hasSizeGreaterThanOrEqualTo(count);
    }
  }

}
