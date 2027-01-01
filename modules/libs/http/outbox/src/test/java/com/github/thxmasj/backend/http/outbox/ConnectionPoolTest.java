package com.github.thxmasj.backend.http.outbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.SocketAddress;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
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
  void clientGivenLimitsHasAPoolOfItsOwn() {
    for (var http11Only : new boolean[] {true, false}) {
      var builder = new NettyHttpClientBuilder().maxWaitForConnection(Duration.ofSeconds(5));
      if (http11Only)
        builder.http11Only();
      var shared = pool(http11Only ? new NettyHttpClientBuilder().http11Only().build() : new NettyHttpClientBuilder().build());
      var own = pool(builder.build());
      var another = pool(builder.build());
      try {
        assertNotSame(shared, own);
        assertNotSame(own, another);
        assertEquals(ConnectionProvider.DEFAULT_POOL_MAX_CONNECTIONS, own.maxConnections());
      } finally {
        own.disposeLater().block(Duration.ofSeconds(5));
        another.disposeLater().block(Duration.ofSeconds(5));
      }
    }
  }

  @Test
  void clientGivenTheMostConnectionsHasAPoolWithThem() {
    var pool = pool(new NettyHttpClientBuilder().http11Only().maxConnections(3).build());
    try {
      assertEquals(3, pool.maxConnections());
    } finally {
      pool.disposeLater().block(Duration.ofSeconds(5));
    }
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

  private static ConnectionProvider pool(HttpClient client) {
    return client.configuration().connectionProvider();
  }

}
