package com.github.thxmasj.backend.http.outbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.thxmasj.backend.http.Headers;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpRequest.Method;
import com.github.thxmasj.backend.http.HttpResponse;
import io.netty.resolver.dns.DnsAddressResolverGroup;
import io.netty.resolver.dns.SingletonDnsServerAddressStreamProvider;
import java.net.ConnectException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.netty.resources.LoopResources;

public class NettyHttpClientTest {

  /// A client with an access token or HTTP Basic credentials adds Authorization itself, which an outbox refuses in a
  /// request message
  @Test
  public void clientWithCredentialsAddsAuthorization() {
    var netty = new NettyHttpClientBuilder().build();
    assertEquals(Set.of("Authorization"), new NettyHttpClient(netty, () -> "token").fixedHeaders());
    assertEquals(Set.of("Authorization"), new NettyHttpClient(netty, "client", "secret").fixedHeaders());
    assertEquals(Set.of(), new NettyHttpClient(netty).fixedHeaders());
    try (var bearer = new AccessTokenSupplier.Builder(dpopTokenEndpoint(), URI.create("http://localhost/token")).clientCredentials("id", "secret").build();
         var dpop = new AccessTokenSupplier.Builder(dpopTokenEndpoint(), URI.create("http://localhost/token")).clientCredentials("id", "secret").dpop().build()) {
      assertEquals(Set.of("Authorization"), new NettyHttpClient(netty, bearer).fixedHeaders());
      assertEquals(Set.of("Authorization", "DPoP"), new NettyHttpClient(netty, dpop).fixedHeaders());
      // Also when the supplier is given as any supplier of tokens
      Supplier<String> tokens = dpop;
      assertEquals(Set.of("Authorization", "DPoP"), new NettyHttpClient(netty, tokens).fixedHeaders());
    }
  }

  /// A token endpoint which gives a token bound by DPoP
  private static HttpClient dpopTokenEndpoint() {
    return (_, _) -> Mono.just(new HttpResponse<>(
        200, "OK", Headers.of(), "{\"access_token\":\"t0ken\",\"token_type\":\"DPoP\",\"expires_in\":3600}".getBytes()
    ));
  }

  /// A request with a token bound by DPoP has a new proof of its method and URL and the token each time it is sent,
  /// also when it is sent again as an outbox does, and one refused for want of a nonce is sent once more with it, which
  /// the next requests to the server have too
  @Test
  public void requestWithTokenBoundByDPoPHasANewProofEachTimeItIsSent() throws Exception {
    var received = new CopyOnWriteArrayList<com.sun.net.httpserver.Headers>();
    var server = com.sun.net.httpserver.HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/", exchange -> {
      received.add(exchange.getRequestHeaders());
      exchange.getRequestBody().readAllBytes();
      if (received.size() == 1) {
        exchange.getResponseHeaders().add("WWW-Authenticate", "DPoP error=\"use_dpop_nonce\", error_description=\"Resource server requires nonce in DPoP proof\"");
        exchange.getResponseHeaders().add("DPoP-Nonce", "server-n0nce");
        exchange.sendResponseHeaders(401, -1);
      } else {
        exchange.sendResponseHeaders(204, -1);
      }
      exchange.close();
    });
    server.start();
    try (var supplier = new AccessTokenSupplier.Builder(dpopTokenEndpoint(), URI.create("http://localhost/token"))
        .clientCredentials("id", "secret")
        .dpop()
        .build()) {
      var client = new NettyHttpClient(new NettyHttpClientBuilder().responseTimeout(Duration.ofSeconds(5)).build(), supplier);
      String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/orders";
      var request = new HttpRequest<>(Method.POST, URI.create(url + "?dry-run=true"), Headers.of("Content-Type", "application/json"), "{}".getBytes());

      assertEquals(204, client.exchange(request, Duration.ofSeconds(5)).block(Duration.ofSeconds(10)).statusCode());
      assertEquals(2, received.size());
      assertEquals(204, client.exchange(request, Duration.ofSeconds(5)).block(Duration.ofSeconds(10)).statusCode());
      assertEquals(3, received.size());

      var jtis = new java.util.HashSet<String>();
      for (int i = 0; i < received.size(); i++) {
        var headers = received.get(i);
        assertEquals(List.of("DPoP t0ken"), headers.get("Authorization"));
        assertEquals(1, headers.get("DPoP").size());
        var claims = TestJwts.proof(headers.getFirst("DPoP")).getJWTClaimsSet();
        assertEquals("POST", claims.getStringClaim("htm"));
        assertEquals(url, claims.getStringClaim("htu"));
        assertEquals(TestJwts.ath("t0ken"), claims.getStringClaim("ath"));
        assertEquals(i == 0 ? null : "server-n0nce", claims.getStringClaim("nonce"));
        jtis.add(claims.getJWTID());
      }
      assertEquals(3, jtis.size());
    } finally {
      server.stop(0);
    }
  }

  /// The client resolves host names with reactor-netty's asynchronous resolver rather than one blocking the event loop,
  /// so that a lookup a name server never answers holds up only its own request, not the others on the same event loop
  @Test
  public void lookupNotAnsweredHoldsUpOnlyItsOwnRequest() throws Exception {
    var built = new NettyHttpClientBuilder().responseTimeout(Duration.ofSeconds(5)).build();
    // No resolver of the builder's own, so reactor-netty's default, Netty's DNS resolver, resolves the host names
    assertNull(built.configuration().resolver());

    var server = com.sun.net.httpserver.HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/", exchange -> {
      exchange.sendResponseHeaders(204, -1);
      exchange.close();
    });
    server.start();
    // A name server that receives the queries and never answers them
    var loop = LoopResources.create("one-event-loop", 1, true);
    try (var nameServer = new DatagramSocket(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0))) {
      // Every connection on one event loop, and the resolver's queries to the name server that never answers
      var client = new NettyHttpClient(built.runOn(loop).resolver(spec -> spec
          .runOn(loop)
          .searchDomains(List.of())
          .queryTimeout(Duration.ofSeconds(30))
          .dnsAddressResolverGroupProvider(dns -> new DnsAddressResolverGroup(
              dns.nameServerProvider(new SingletonDnsServerAddressStreamProvider((InetSocketAddress) nameServer.getLocalSocketAddress()))))));
      int port = server.getAddress().getPort();

      var unanswered = new AtomicReference<HttpResponse<byte[]>>();
      var waiting = client.exchange(new HttpRequest<>(Method.GET, URI.create("http://unanswered.test:" + port + "/")), Duration.ofSeconds(30))
          .subscribe(unanswered::set, _ -> {});
      try {
        var response = client.exchange(new HttpRequest<>(Method.GET, URI.create("http://127.0.0.1:" + port + "/")), Duration.ofSeconds(5))
            .block(Duration.ofSeconds(10));
        assertEquals(204, response.statusCode());
        assertFalse(waiting.isDisposed());
        assertNull(unanswered.get());
      } finally {
        waiting.dispose();
      }
    } finally {
      loop.disposeLater().block(Duration.ofSeconds(10));
      server.stop(0);
    }
  }

  /// A request refused for want of a nonce again is not sent a third time, and its refusal is the response
  @Test
  public void requestIsSentAgainForANonceOnce() throws Exception {
    var received = new AtomicInteger();
    var server = com.sun.net.httpserver.HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/", exchange -> {
      received.incrementAndGet();
      exchange.getResponseHeaders().add("WWW-Authenticate", "DPoP error=\"use_dpop_nonce\"");
      exchange.getResponseHeaders().add("DPoP-Nonce", "n0nce-" + received.get());
      exchange.sendResponseHeaders(401, -1);
      exchange.close();
    });
    server.start();
    try (var supplier = new AccessTokenSupplier.Builder(dpopTokenEndpoint(), URI.create("http://localhost/token"))
        .clientCredentials("id", "secret")
        .dpop()
        .build()) {
      var client = new NettyHttpClient(new NettyHttpClientBuilder().responseTimeout(Duration.ofSeconds(5)).build(), supplier);
      var request = new HttpRequest<byte[]>(Method.GET, URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"));
      assertEquals(401, client.exchange(request, Duration.ofSeconds(5)).block(Duration.ofSeconds(10)).statusCode());
      assertEquals(2, received.get());
    } finally {
      server.stop(0);
    }
  }

  /// The access token is fetched when the response is subscribed to, not when the exchange is asked for, and a request
  /// without one isn't sent
  @Test
  public void requestWithoutAccessTokenIsNotSent() {
    var failure = new AccessTokenSupplier.AccessFailed("No access token available");
    var fetches = new AtomicInteger();
    var client = new NettyHttpClient(new NettyHttpClientBuilder().build(), () -> {
      fetches.incrementAndGet();
      throw failure;
    });
    var request = new HttpRequest<byte[]>(Method.GET, URI.create("http://127.0.0.1:1/"));
    var response = client.exchange(request, Duration.ofSeconds(1));
    assertEquals(0, fetches.get());
    var e = assertThrows(RuntimeException.class, () -> response.block(Duration.ofSeconds(10)));
    var noAccessToken = assertInstanceOf(HttpClient.NoAccessTokenException.class, e, () -> e.toString());
    assertSame(failure, noAccessToken.getCause());
    assertEquals(1, fetches.get());
  }

  /// A supplier which blocks is given up on shortly before the time the request may wait has passed, as an
  /// [AccessTokenSupplier] is, so that the request of an action is told as one not sent within its timeout
  @Test
  public void requestGivesUpOnABlockingSupplierBeforeItMayWaitNoLonger() {
    var client = new NettyHttpClient(new NettyHttpClientBuilder().build(), () -> {
      try {
        Thread.sleep(5000);
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      }
      return "late";
    });
    var maxWait = Duration.ofMillis(1500);
    long start = System.nanoTime();
    var e = assertThrows(
        RuntimeException.class,
        () -> client.exchange(new HttpRequest<>(Method.GET, URI.create("http://127.0.0.1:1/")), maxWait)
            .block(Duration.ofSeconds(10))
    );
    assertInstanceOf(HttpClient.NoAccessTokenException.class, e, () -> e.toString());
    var waited = Duration.ofNanos(System.nanoTime() - start);
    assertTrue(waited.compareTo(maxWait) < 0, "Gave up after the time it may wait: " + waited);
  }

  /// A request with no time left to wait for a token takes the one the supplier has, rather than give up before the
  /// supplier could give it
  @Test
  public void requestWithNoTimeLeftToWaitTakesTheTokenTheSupplierHas() {
    var supplied = new AtomicInteger();
    var client = new NettyHttpClient(new NettyHttpClientBuilder().build(), () -> {
      supplied.incrementAndGet();
      return "t0ken";
    });
    var e = assertThrows(
        RuntimeException.class,
        () -> client.exchange(new HttpRequest<>(Method.GET, URI.create("http://127.0.0.1:1/")), Duration.ofMillis(100))
            .block(Duration.ofSeconds(10))
    );
    // Sent, with the token, to a port where nothing listens
    assertInstanceOf(ConnectException.class, e.getCause(), () -> e.toString());
    assertEquals(1, supplied.get());
  }

  /// A request waits for the first token until shortly before the time it may wait has passed, and then isn't sent, so
  /// that the request of an action is told as one not sent within its timeout rather than one which timed out
  @Test
  public void requestGivesUpWaitingForTheFirstAccessTokenBeforeItMayWaitNoLonger() {
    HttpClient tokenEndpoint = (_, _) -> Mono.never();
    try (var supplier = new AccessTokenSupplier.Builder(tokenEndpoint, URI.create("http://localhost/token"))
        .clientCredentials("id", "secret")
        .build()) {
      var client = new NettyHttpClient(new NettyHttpClientBuilder().build(), supplier);
      var maxWait = Duration.ofMillis(1500);
      long start = System.nanoTime();
      var e = assertThrows(
          RuntimeException.class,
          () -> client.exchange(new HttpRequest<>(Method.GET, URI.create("http://127.0.0.1:1/")), maxWait)
              .block(Duration.ofSeconds(10))
      );
      assertInstanceOf(HttpClient.NoAccessTokenException.class, e, () -> e.toString());
      var waited = Duration.ofNanos(System.nanoTime() - start);
      assertTrue(waited.compareTo(maxWait) < 0, "Gave up after the time it may wait: " + waited);
    }
  }

  /// A request sent before the supplier has fetched its first token is sent once it has
  @Test
  public void requestWaitsForTheFirstAccessToken() {
    HttpClient tokenEndpoint = (_, _) -> Mono.delay(Duration.ofMillis(300)).map(_ -> new HttpResponse<>(
        200, "OK", Headers.of(), "{\"access_token\":\"t0ken\",\"expires_in\":3600}".getBytes()
    ));
    try (var supplier = new AccessTokenSupplier.Builder(tokenEndpoint, URI.create("http://localhost/token"))
        .clientCredentials("id", "secret")
        .build()) {
      var client = new NettyHttpClient(new NettyHttpClientBuilder().build(), supplier);
      var e = assertThrows(
          RuntimeException.class,
          () -> client.exchange(new HttpRequest<>(Method.GET, URI.create("http://127.0.0.1:1/")), Duration.ofSeconds(5))
              .block(Duration.ofSeconds(10))
      );
      // Sent, with the token, to a port where nothing listens
      assertInstanceOf(ConnectException.class, e.getCause(), () -> e.toString());
    }
  }

  /// An expired token is no token, e.g. as fetching a new one failed
  @Test
  public void expiredAccessTokenIsNotGiven() {
    var now = new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));
    var clock = new Clock() {
      public ZoneId getZone() {return ZoneOffset.UTC;}
      public Clock withZone(ZoneId zone) {return this;}
      public Instant instant() {return now.get();}
    };
    HttpClient tokenEndpoint = (_, _) -> Mono.just(new HttpResponse<>(
        200, "OK", Headers.of(), "{\"access_token\":\"t0ken\",\"expires_in\":3600}".getBytes()
    ));
    try (var supplier = new AccessTokenSupplier.Builder(tokenEndpoint, URI.create("http://localhost/token"))
        .clientCredentials("id", "secret")
        .clock(clock)
        .build()) {
      assertEquals("t0ken", supplier.get());
      assertEquals("t0ken", supplier.current());
      now.set(now.get().plus(Duration.ofHours(1)));
      assertThrows(AccessTokenSupplier.AccessFailed.class, supplier::current);
      assertThrows(AccessTokenSupplier.AccessFailed.class, () -> supplier.token(Duration.ZERO).block());
    }
  }

  /// A token endpoint which gives `first`, which expires in 11 s, so that it is fetched again after 1 s, and then
  /// `second`, which doesn't expire within the test
  private static HttpClient refreshingTokenEndpoint() {
    var fetches = new AtomicInteger();
    return (_, _) -> Mono.fromSupplier(() -> fetches.getAndIncrement() == 0
        ? "{\"access_token\":\"first\",\"expires_in\":11}"
        : "{\"access_token\":\"second\",\"expires_in\":3600}"
    ).map(body -> new HttpResponse<>(200, "OK", Headers.of(), body.getBytes()));
  }

  /// A clock which stands still until moved
  private static Clock movable(AtomicReference<Instant> now) {
    return new Clock() {
      public ZoneId getZone() {return ZoneOffset.UTC;}
      public Clock withZone(ZoneId zone) {return this;}
      public Instant instant() {return now.get();}
    };
  }

  /// A request whose token has expired, as the endpoint is slow to give the next one, waits for it, without blocking
  @Test
  public void requestWaitsForTheNextTokenWhenTheLastOneHasExpired() {
    var now = new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));
    try (var supplier = new AccessTokenSupplier.Builder(refreshingTokenEndpoint(), URI.create("http://localhost/token"))
        .clientCredentials("id", "secret")
        .clock(movable(now))
        .build()) {
      assertEquals("first", supplier.token(Duration.ofSeconds(5)).block());
      now.set(now.get().plusSeconds(20));
      assertEquals("second", supplier.token(Duration.ofSeconds(5)).block(Duration.ofSeconds(10)));
    }
  }

  /// So does a caller of `get`, by blocking
  @Test
  public void getWaitsForTheNextTokenWhenTheLastOneHasExpired() {
    var now = new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));
    try (var supplier = new AccessTokenSupplier.Builder(refreshingTokenEndpoint(), URI.create("http://localhost/token"))
        .clientCredentials("id", "secret")
        .clock(movable(now))
        .build()) {
      assertEquals("first", supplier.get());
      now.set(now.get().plusSeconds(20));
      assertEquals("second", supplier.get());
    }
  }


  /// A request which gives up waiting for a token is forgotten, so that requests giving up while the token endpoint is
  /// unavailable don't pile up until a token is fetched
  @Test
  public void requestWhichGivesUpWaitingForATokenIsForgotten() {
    HttpClient tokenEndpoint = (_, _) -> Mono.never();
    try (var supplier = new AccessTokenSupplier.Builder(tokenEndpoint, URI.create("http://localhost/token"))
        .clientCredentials("id", "secret")
        .build()) {
      for (int i = 0; i < 100; i++)
        assertThrows(AccessTokenSupplier.AccessFailed.class, () -> supplier.token(Duration.ofMillis(1)).block());
      var waiting = supplier.token(Duration.ofSeconds(10)).subscribe(_ -> {}, _ -> {});
      assertEquals(1, supplier.waiting());
      waiting.dispose();
      assertEquals(0, supplier.waiting());
    }
  }

}
