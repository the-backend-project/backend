package com.github.thxmasj.backend.http;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

public class NettyHttpClientTest {

  /// A client with an access token or HTTP Basic credentials adds Authorization itself, which an outbox refuses in a
  /// request message
  @Test
  public void clientWithCredentialsAddsAuthorization() {
    var netty = new NettyHttpClientBuilder().build();
    assertEquals(Set.of("Authorization"), new NettyHttpClient(netty, () -> "token").fixedHeaders());
    assertEquals(Set.of("Authorization"), new NettyHttpClient(netty, "client", "secret").fixedHeaders());
    assertEquals(Set.of(), new NettyHttpClient(netty).fixedHeaders());
  }

  /// An outbox takes the timeout of its client as the timeout of its forward action
  @Test
  public void timeoutIsTheResponseTimeoutIfAny() {
    assertEquals(Optional.of(Duration.ofSeconds(3)), new NettyHttpClient(new NettyHttpClientBuilder().responseTimeout(Duration.ofSeconds(3)).build()).timeout());
    assertEquals(Optional.empty(), new NettyHttpClient(new NettyHttpClientBuilder().build()).timeout());
  }
}
