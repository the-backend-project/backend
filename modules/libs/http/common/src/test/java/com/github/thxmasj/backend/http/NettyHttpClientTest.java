package com.github.thxmasj.backend.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.thxmasj.backend.core.Action;
import com.github.thxmasj.backend.http.HttpRequest.Method;
import java.net.ConnectException;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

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
    var response = client.exchange(new HttpRequest<>(Method.GET, URI.create("http://127.0.0.1:1/")));
    assertEquals(0, fetches.get());
    var e = assertThrows(RuntimeException.class, () -> response.block(Duration.ofSeconds(10)));
    var unavailable = assertInstanceOf(HttpClient.AccessTokenUnavailableException.class, e, () -> e.toString());
    assertSame(failure, unavailable.getCause());
    assertEquals(1, fetches.get());
  }

  /// The request of an action waits for the first token until shortly before the action's timeout passes, and then
  /// isn't sent, so that it is told as one not sent within the timeout rather than one which timed out
  @Test
  public void requestOfAnActionGivesUpWaitingForTheFirstAccessTokenBeforeItsTimeout() {
    HttpClient tokenEndpoint = _ -> Mono.never();
    try (var supplier = new AccessTokenSupplier.Builder(tokenEndpoint, URI.create("http://localhost/token"))
        .clientCredentials("id", "secret")
        .build()) {
      var client = new NettyHttpClient(new NettyHttpClientBuilder().build(), supplier);
      var deadline = Instant.now().plus(Duration.ofMillis(1500));
      var e = assertThrows(
          RuntimeException.class,
          () -> client.exchange(new HttpRequest<>(Method.GET, URI.create("http://127.0.0.1:1/")))
              .contextWrite(ctx -> ctx.put(Action.Deadline.class, new Action.Deadline(deadline)))
              .block(Duration.ofSeconds(10))
      );
      assertInstanceOf(HttpClient.AccessTokenUnavailableException.class, e, () -> e.toString());
      assertTrue(Instant.now().isBefore(deadline), "Gave up after the deadline");
    }
  }

  /// A request sent before the supplier has fetched its first token is sent once it has
  @Test
  public void requestWaitsForTheFirstAccessToken() {
    HttpClient tokenEndpoint = _ -> Mono.delay(Duration.ofMillis(300)).map(_ -> new HttpResponse<>(
        200, "OK", Headers.of(), "{\"access_token\":\"t0ken\",\"expires_in\":3600}".getBytes()
    ));
    try (var supplier = new AccessTokenSupplier.Builder(tokenEndpoint, URI.create("http://localhost/token"))
        .clientCredentials("id", "secret")
        .build()) {
      var client = new NettyHttpClient(new NettyHttpClientBuilder().build(), supplier);
      var e = assertThrows(
          RuntimeException.class,
          () -> client.exchange(new HttpRequest<>(Method.GET, URI.create("http://127.0.0.1:1/"))).block(Duration.ofSeconds(10))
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
    HttpClient tokenEndpoint = _ -> Mono.just(new HttpResponse<>(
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
    }
  }
}
