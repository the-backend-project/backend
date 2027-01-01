package com.github.thxmasj.backend.http.outbox;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpRequest.Method;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.Disposable;

/// A request which gets no connection from reactor-netty's pool isn't sent, so the Netty client tells it as a
/// [ConnectException]. This runs a real pool rather than making its exceptions, so that it fails if reactor-netty
/// changes how it tells an exhausted pool, e.g. by wrapping its exceptions or replacing the shaded ones
/// [NettyHttpClient#classified] refers to. The pool is that of a client [NettyHttpClientBuilder] builds with limits of
/// its own, so that it fails too if the builder stops giving the pool the limits. The builder keeps the pool, so it
/// isn't disposed: each test's server has a port of its own, which the pool keeps apart.
class PoolExhaustedTest {

  private ServerSocket server;
  private reactor.netty.http.client.HttpClient httpClient;
  private final List<Disposable> pending = new ArrayList<>();

  /// A server which never accepts, so the connections the operating system completes for it are never answered, and
  /// a client of one connection to a server, which a request waits 200 ms for, and only one request at a time
  @BeforeEach
  void setUp() throws IOException {
    server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
    httpClient = new NettyHttpClientBuilder()
        .http11Only()
        .maxConnections(1)
        .maxWaitingRequests(1)
        .maxWaitForConnection(Duration.ofMillis(200))
        .build();
  }

  @AfterEach
  void tearDown() throws IOException {
    pending.forEach(Disposable::dispose);
    server.close();
  }

  private NettyHttpClient client() {
    return new NettyHttpClient(httpClient);
  }

  private HttpRequest<byte[]> request() {
    return new HttpRequest<>(Method.GET, URI.create("http://127.0.0.1:" + server.getLocalPort() + "/"));
  }

  /// Holds the pool's only connection with a request which is never answered
  private void holdTheConnection(NettyHttpClient client) throws InterruptedException {
    pending.add(client.exchange(request(), Duration.ZERO).subscribe(_ -> {}, _ -> {}));
    // Time for the request to acquire the connection before the next one asks for it
    Thread.sleep(300);
  }

  /// A request now fails as one not sent: a [ConnectException], which `block` wraps, as it is checked
  private void assertNotSent(NettyHttpClient client) {
    var e = assertThrows(
        RuntimeException.class,
        () -> client.exchange(request(), Duration.ZERO).block(Duration.ofSeconds(10))
    );
    assertInstanceOf(ConnectException.class, e.getCause(), () -> e.toString());
  }

  @Test
  void requestWhichGetsNoConnectionInTimeIsAConnectException() throws InterruptedException {
    var client = client();
    holdTheConnection(client);
    assertNotSent(client);
  }

  @Test
  void requestBeyondThePendingLimitIsAConnectException() throws InterruptedException {
    var client = client();
    holdTheConnection(client);
    // Waits for the connection, up to the pending limit of one
    pending.add(client.exchange(request(), Duration.ZERO).subscribe(_ -> {}, _ -> {}));
    assertNotSent(client);
  }

}
