package com.github.thxmasj.backend.http.outbox;

import static org.assertj.core.api.Assertions.assertThat;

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

}
