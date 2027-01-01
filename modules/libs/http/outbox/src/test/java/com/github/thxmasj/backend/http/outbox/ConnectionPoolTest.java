package com.github.thxmasj.backend.http.outbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.SocketAddress;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.http.Http2SslContextSpec;
import reactor.netty.http.HttpProtocol;
import reactor.netty.http.HttpResources;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.server.HttpServer;
import reactor.netty.resources.ConnectionPoolMetrics;
import reactor.netty.resources.ConnectionProvider;

/// The clients [NettyHttpClientBuilder] builds don't use reactor-netty's default pool, which keeps idle connections
/// until their servers close them and what it keeps for each server for as long as the process runs, and take limits
/// of their own
class ConnectionPoolTest {

  @Test
  void clientsSpeakingHttp11OnlyShareAPoolOtherThanReactorNettysDefault() {
    var pool = pool(new NettyHttpClientBuilder().http11Only().build());
    assertFalse(pool instanceof HttpResources, () -> pool.toString());
    assertSame(pool, pool(new NettyHttpClientBuilder().http11Only().build()));
    assertNotSame(pool, pool(new NettyHttpClientBuilder().build()));
  }

  @Test
  void clientsSpeakingHttp2ShareAPoolOtherThanReactorNettysDefault() {
    var pool = pool(new NettyHttpClientBuilder().build());
    assertFalse(pool instanceof HttpResources, () -> pool.toString());
    assertSame(pool, pool(new NettyHttpClientBuilder().build()));
  }

  @Test
  void clientsGivenTheSameLimitsShareAPoolOfTheirOwn() {
    for (var http11Only : new boolean[] {true, false}) {
      var shared = pool(builder(http11Only).build());
      var own = pool(builder(http11Only).maxWaitForConnection(Duration.ofSeconds(5)).build());
      assertNotSame(shared, own);
      assertSame(own, pool(builder(http11Only).maxWaitForConnection(Duration.ofSeconds(5)).build()));
      assertNotSame(own, pool(builder(http11Only).maxWaitForConnection(Duration.ofSeconds(6)).build()));
      assertEquals(ConnectionProvider.DEFAULT_POOL_MAX_CONNECTIONS, own.maxConnections());
    }
  }

  @Test
  void clientGivenTheMostConnectionsHasAPoolWithThem() {
    assertEquals(3, pool(builder(true).maxConnections(3).build()).maxConnections());
  }

  /// Limits given the default values are the defaults
  @Test
  void clientGivenTheDefaultLimitsSharesTheDefaultPool() {
    assertSame(
        pool(builder(true).build()),
        pool(builder(true).maxConnections(ConnectionProvider.DEFAULT_POOL_MAX_CONNECTIONS).build())
    );
  }

  @Test
  void waitsForAConnectionOfTheSameMillisecondsShareAPool() {
    assertSame(
        pool(builder(true).maxWaitForConnection(Duration.ofMillis(1000)).build()),
        pool(builder(true).maxWaitForConnection(Duration.ofNanos(1_000_000_500)).build())
    );
  }

  /// reactor-netty's pool of HTTP/2 doesn't limit the requests waiting
  @Test
  void clientSpeakingHttp2GivenTheMostRequestsWaitingIsntBuilt() {
    assertThrows(IllegalArgumentException.class, () -> builder(false).maxWaitingRequests(1).build());
    builder(true).maxWaitingRequests(1).build();
  }

  private static NettyHttpClientBuilder builder(boolean http11Only) {
    var builder = new NettyHttpClientBuilder();
    return http11Only ? builder.http11Only() : builder;
  }

  /// With the pool's times shortened from a minute and five minutes, and the pool kept for the server watched through
  /// the pool's metrics, which are registered when it is made and deregistered when it is let go of
  @Test
  void poolOfHttp11ClosesAnIdleConnectionAndLetsGoOfAnInactiveServer() throws InterruptedException {
    var closed = new CountDownLatch(1);
    var server = HttpServer.create()
        .host("127.0.0.1")
        .port(0)
        .doOnConnection(connection -> connection.onDispose(closed::countDown))
        .handle((_, response) -> response.sendString(Mono.just("hello")))
        .bindNow();
    var registered = new CountDownLatch(1);
    var deregistered = new CountDownLatch(1);
    var registrar = new ConnectionProvider.MeterRegistrar() {
      @Override
      public void registerMetrics(String poolName, String id, SocketAddress remoteAddress, ConnectionPoolMetrics metrics) {
        registered.countDown();
      }

      @Override
      public void deRegisterMetrics(String poolName, String id, SocketAddress remoteAddress) {
        deregistered.countDown();
      }
    };
    var pool = NettyHttpClientBuilder.pool(false, 4, 8, Duration.ofSeconds(5), Duration.ofMillis(200), Duration.ofMillis(500))
        .mutate()
        .metrics(true, () -> registrar)
        .build();
    try {
      var body = HttpClient.create(pool)
          .get()
          .uri("http://127.0.0.1:" + server.port() + "/")
          .responseSingle((_, content) -> content.asString())
          .block(Duration.ofSeconds(5));
      assertEquals("hello", body);
      assertEquals(0, registered.getCount(), "No pool was made for the server");
      assertTrue(closed.await(5, TimeUnit.SECONDS), "The idle connection wasn't closed");
      assertTrue(deregistered.await(5, TimeUnit.SECONDS), "The pool of the server wasn't let go of");
    } finally {
      pool.disposeLater().block(Duration.ofSeconds(5));
      server.disposeNow();
    }
  }

  /// A burst of requests to a server speaking HTTP/2 the client has no connection to yet waits for the one connection
  /// it may open, which carries them all as streams, rather than being refused beyond twice the connections
  @Test
  void burstToAServerOfHttp2WaitsForTheConnectionBeingOpened() throws Exception {
    byte[] certificate;
    byte[] key;
    try (var c = resource("tls/server-certificate.pem"); var k = resource("tls/server-key.pem")) {
      certificate = c.readAllBytes();
      key = k.readAllBytes();
    }
    var x509 = (X509Certificate) CertificateFactory.getInstance("X.509")
        .generateCertificate(new ByteArrayInputStream(certificate));
    var server = HttpServer.create()
        .host("127.0.0.1")
        .port(0)
        .protocol(HttpProtocol.H2)
        .secure(ssl -> ssl.sslContext(
            Http2SslContextSpec.forServer(new ByteArrayInputStream(certificate), new ByteArrayInputStream(key))))
        .handle((_, response) -> response.sendString(Mono.just("hello")))
        .bindNow();
    var httpClient = new NettyHttpClientBuilder().serverTrustCertificate(x509).maxConnections(1).build();
    try {
      var bodies = Flux.range(0, 100)
          .flatMap(_ -> httpClient.get()
              .uri("https://127.0.0.1:" + server.port() + "/")
              .responseSingle((_, content) -> content.asString()))
          .collectList()
          .block(Duration.ofSeconds(10));
      assertEquals(100, bodies.size());
    } finally {
      server.disposeNow();
    }
  }

  @Test
  void theMostConnectionsMayBeAsManyAsAnIntHolds() {
    for (var http11Only : new boolean[] {true, false})
      assertEquals(Integer.MAX_VALUE, pool(builder(http11Only).maxConnections(Integer.MAX_VALUE).build()).maxConnections());
  }

  /// reactor-netty's pool waits without end for a wait of zero, which its milliseconds round a wait shorter than one to
  @Test
  void waitForAConnectionShorterThanAMillisecondIsRefused() {
    assertThrows(IllegalArgumentException.class, () -> new NettyHttpClientBuilder().maxWaitForConnection(Duration.ZERO));
    assertThrows(IllegalArgumentException.class, () -> new NettyHttpClientBuilder().maxWaitForConnection(Duration.ofNanos(999_999)));
    assertThrows(IllegalArgumentException.class, () -> new NettyHttpClientBuilder().maxWaitForConnection(Duration.ofMillis(-1)));
    new NettyHttpClientBuilder().maxWaitForConnection(Duration.ofMillis(1));
  }

  private static InputStream resource(String name) {
    return ConnectionPoolTest.class.getClassLoader().getResourceAsStream(name);
  }

  private static ConnectionProvider pool(HttpClient client) {
    return client.configuration().connectionProvider();
  }

}
