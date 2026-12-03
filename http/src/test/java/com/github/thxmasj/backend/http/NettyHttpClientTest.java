package com.github.thxmasj.backend.http;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.netty.channel.ChannelOption;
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

  /// An outbox computes the timeout of its forward action from the timeouts of its client
  @Test
  public void timeoutsAreThoseOfTheNettyClient() {
    var client = new NettyHttpClient(new NettyHttpClientBuilder().responseTimeout(Duration.ofSeconds(3)).build()
        .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 2000));
    assertEquals(Duration.ofSeconds(2), client.connectTimeout());
    assertEquals(Optional.of(Duration.ofSeconds(3)), client.responseTimeout());
    assertEquals(Duration.ofSeconds(45), client.poolAcquireTimeout());
  }

  @Test
  public void timeoutsAreNettysDefaultsUnlessSet() {
    var client = new NettyHttpClient(new NettyHttpClientBuilder().build());
    assertEquals(Duration.ofSeconds(30), client.connectTimeout());
    assertEquals(Optional.empty(), client.responseTimeout());
  }
}
