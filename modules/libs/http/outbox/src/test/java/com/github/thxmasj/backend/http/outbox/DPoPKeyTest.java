package com.github.thxmasj.backend.http.outbox;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.thxmasj.backend.http.Headers;
import com.github.thxmasj.backend.http.HttpRequest.Method;
import com.github.thxmasj.backend.http.HttpResponse;
import java.net.URI;
import java.time.Clock;
import java.util.List;
import org.junit.jupiter.api.Test;

public class DPoPKeyTest {

  /// A `WWW-Authenticate` value asks for a nonce if its `DPoP` challenge has the error, quoted or not, wherever the
  /// challenge is among the others
  @Test
  public void challengeAsksForANonceIfItsDPoPChallengeHasTheError() {
    for (String value : List.of(
        "DPoP error=\"use_dpop_nonce\"",
        "DPoP error=use_dpop_nonce",
        "dpop algs=\"ES256\", error=\"use_dpop_nonce\", error_description=\"Resource server requires nonce in DPoP proof\"",
        "Bearer realm=\"api\", DPoP algs=\"ES256\", error=\"use_dpop_nonce\"",
        "Basic dXNlcjpwYXNz==, DPoP error=\"use_dpop_nonce\"",
        "DPoP realm=\"a, b\", error = \"use_dpop_nonce\""
    ))
      assertThat(DPoPKey.asksForNonce(value)).as(value).isTrue();
    for (String value : List.of(
        "DPoP error=\"invalid_token\"",
        "DPoP algs=\"ES256\", Bearer error=\"use_dpop_nonce\"",
        "Bearer error=\"use_dpop_nonce\"",
        "DPoP error_description=\"use_dpop_nonce\"",
        "DPoP realm=\"error=\\\"use_dpop_nonce\\\"\"",
        "",
        "DPoP"
    ))
      assertThat(DPoPKey.asksForNonce(value)).as(value).isFalse();
  }


  /// The origin of a URL is its scheme, host and port, normalized, also of a host which isn't a server name to URI,
  /// e.g. a Docker service name with an underscore
  @Test
  public void originIsTheSchemeHostAndPort() {
    assertThat(DPoPKey.origin(URI.create("HTTPS://user:pw@API.example.com:443/a?b"))).isEqualTo("https://api.example.com");
    assertThat(DPoPKey.origin(URI.create("http://token_server:8080/token"))).isEqualTo("http://token_server:8080");
    assertThat(DPoPKey.origin(URI.create("http://user@Token_Server:80/token"))).isEqualTo("http://token_server");
    assertThatThrownBy(() -> DPoPKey.origin(URI.create("/token"))).isInstanceOf(IllegalArgumentException.class);
  }

  /// A proof for a server whose host isn't a server name to URI is made, with the host as written
  @Test
  public void proofIsMadeForAHostWhichIsNotAServerName() throws Exception {
    String proof = new DPoPKey(Clock.systemUTC()).proof(Method.POST, URI.create("http://token_server:8080/token?x"), null);
    assertThat(TestJwts.proof(proof).getJWTClaimsSet().getStringClaim("htu")).isEqualTo("http://token_server:8080/token");
  }

  /// Nonces are kept of the servers used last only, so that a client calling many keeps a bounded number
  @Test
  public void noncesAreKeptOfTheServersUsedLast() throws Exception {
    var key = new DPoPKey(Clock.systemUTC());
    URI first = URI.create("https://first.example.com/");
    key.nonceRequired(first, nonce("first-n0nce"));
    for (int i = 0; i < DPoPKey.maxNonces; i++) {
      // The first server is used now and then, so it is kept
      if (i % 50 == 0)
        key.proof(Method.GET, first, null);
      key.nonceRequired(URI.create("https://server-" + i + ".example.com/"), nonce("n0nce-" + i));
    }
    assertThat(TestJwts.proof(key.proof(Method.GET, first, null)).getJWTClaimsSet().getStringClaim("nonce")).isEqualTo("first-n0nce");
    assertThat(TestJwts.proof(key.proof(Method.GET, URI.create("https://server-0.example.com/"), null)).getJWTClaimsSet().getClaim("nonce")).isNull();
    assertThat(TestJwts.proof(key.proof(Method.GET, URI.create("https://server-99.example.com/"), null)).getJWTClaimsSet().getStringClaim("nonce")).isEqualTo("n0nce-99");
  }

  private static HttpResponse<byte[]> nonce(String nonce) {
    return new HttpResponse<>(200, "OK", Headers.of("DPoP-Nonce", nonce), "{}".getBytes(UTF_8));
  }

}
