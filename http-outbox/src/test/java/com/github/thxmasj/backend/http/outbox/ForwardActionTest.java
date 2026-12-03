package com.github.thxmasj.backend.http.outbox;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.github.thxmasj.backend.http.HttpClient;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpResponse;
import com.github.thxmasj.backend.http.JdkHttpClient;
import com.github.thxmasj.backend.http.NettyHttpClient;
import com.github.thxmasj.backend.http.NettyHttpClientBuilder;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

/// The timeout of a forward action, how long its outcome may take, is computed from the timeouts of its client
public class ForwardActionTest {

  static final Duration inflightTimeout = Duration.ofSeconds(7);

  @Test
  public void timeoutWithJdkClientIsItsConnectTimeoutAndRequestTimeout() {
    assertEquals(Duration.ofSeconds(20), ForwardAction.of(new JdkHttpClient(), inflightTimeout).timeout());
  }

  @Test
  public void timeoutWithNettyClientIsItsPoolAcquireTimeoutConnectTimeoutAndResponseTimeout() {
    var netty = new NettyHttpClientBuilder().responseTimeout(Duration.ofSeconds(3)).build();
    assertEquals(Duration.ofSeconds(45 + 30 + 3), ForwardAction.of(new NettyHttpClient(netty), inflightTimeout).timeout());
  }

  /// A Netty client without a response timeout waits for the response as long as the outbox does
  @Test
  public void timeoutWithNettyClientWithoutResponseTimeoutHasTheInflightTimeoutInstead() {
    var netty = new NettyHttpClientBuilder().build();
    assertEquals(Duration.ofSeconds(45 + 30 + 7), ForwardAction.of(new NettyHttpClient(netty), inflightTimeout).timeout());
  }

  /// The timeouts of another client aren't known, so the outcome is waited for as long as the outbox does
  @Test
  public void timeoutWithAnotherClientIsTheInflightTimeout() {
    HttpClient other = (HttpRequest<byte[]> _) -> Mono.<HttpResponse<byte[]>>never();
    assertEquals(inflightTimeout, ForwardAction.of(other, inflightTimeout).timeout());
  }

}
