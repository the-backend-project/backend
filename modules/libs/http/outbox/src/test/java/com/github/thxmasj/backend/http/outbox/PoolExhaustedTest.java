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
import reactor.netty.resources.ConnectionProvider;

/// A request which gets no connection from reactor-netty's pool isn't sent, so the Netty client tells it as a
/// [ConnectException]. This runs a real pool rather than making its exceptions, so that it fails if reactor-netty
/// changes how it tells an exhausted pool, e.g. by wrapping its exceptions or replacing the shaded ones
/// [NettyHttpClient#classified] refers to.
class PoolExhaustedTest {

  private ServerSocket server;
  private ConnectionProvider pool;
  private final List<Disposable> pending = new ArrayList<>();

  /// A server which never accepts, so the connections the operating system completes for it are never answered, and
  /// a pool of one connection, which a request waits 200 ms for, and only one request at a time
  @BeforeEach
  void setUp() throws IOException {
    server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
    pool = ConnectionProvider.builder("exhausted")
        .maxConnections(1)
        .pendingAcquireTimeout(Duration.ofMillis(200))
        .pendingAcquireMaxCount(1)
        .build();
  }

  @AfterEach
  void tearDown() throws IOException {
    pending.forEach(Disposable::dispose);
    pool.disposeLater().block(Duration.ofSeconds(5));
    server.close();
  }

  private NettyHttpClient client() {
    return new NettyHttpClient(reactor.netty.http.client.HttpClient.create(pool));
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
