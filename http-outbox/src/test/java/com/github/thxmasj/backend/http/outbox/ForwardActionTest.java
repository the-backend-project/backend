package com.github.thxmasj.backend.http.outbox;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.github.thxmasj.backend.http.NettyHttpClient;
import com.github.thxmasj.backend.http.NettyHttpClientBuilder;
import java.time.Duration;
import org.junit.jupiter.api.Test;

public class ForwardActionTest {

  /// An outbox request moves on by its inflight timeout at the latest, whatever the timeouts of its HTTP client
  @Test
  public void timeoutIsTheInflightTimeoutOfTheOutbox() {
    var client = new NettyHttpClient(new NettyHttpClientBuilder().responseTimeout(Duration.ofSeconds(3)).build());
    assertEquals(Duration.ofSeconds(7), new ForwardAction(client, Duration.ofSeconds(7)).timeout());
  }

}
