package com.github.thxmasj.backend.http;

import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.ssl.NotSslRecordException;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import reactor.core.publisher.Mono;
// The exceptions reactor-netty's pool fails an acquire with, as it is: shaded, but exported (in its OSGi manifest, and
// as an automatic module), and with no public type which tells them apart. A version moving them breaks the build, and
// one wrapping them instead fails PoolExhaustedTest, which runs a real pool.
import reactor.netty.internal.shaded.reactor.pool.PoolAcquirePendingLimitException;
import reactor.netty.internal.shaded.reactor.pool.PoolAcquireTimeoutException;

public class NettyHttpClient implements HttpClient {

  private final reactor.netty.http.client.HttpClient nettyHttpClient;
  /// How long before the time a request may wait has passed it gives up waiting for the first access token, so that
  /// the caller, e.g. the action of an outbox request, is told the token is missing before it gives up itself
  private static final Duration TOKEN_WAIT_MARGIN = Duration.ofMillis(500);

  /// The fixed headers of a request, given how long it may wait for them
  private final Function<Duration, Mono<Map<String, String>>> fixedHeaders;
  private final Set<String> fixedHeaderNames;

  public NettyHttpClient(reactor.netty.http.client.HttpClient nettyHttpClient) {
    this.nettyHttpClient = nettyHttpClient;
    this.fixedHeaders = _ -> Mono.just(Map.of());
    this.fixedHeaderNames = Set.of();
  }

  /// A client which sends the token the supplier fetched last. Until the supplier has fetched its first token, a
  /// request waits for it, without blocking, until shortly before the time it may wait has passed (see [#exchange]). A
  /// request without a token isn't sent.
  public NettyHttpClient(reactor.netty.http.client.HttpClient nettyHttpClient, AccessTokenSupplier accessToken) {
    this.nettyHttpClient = nettyHttpClient;
    this.fixedHeaders = maxWait -> accessToken.token(maxWait.minus(TOKEN_WAIT_MARGIN)).map(NettyHttpClient::bearer);
    this.fixedHeaderNames = Set.of("Authorization");
  }

  /// A client which sends the token the supplier gives
  public NettyHttpClient(reactor.netty.http.client.HttpClient nettyHttpClient, Supplier<String> accessToken) {
    this.nettyHttpClient = nettyHttpClient;
    this.fixedHeaders = _ -> Mono.fromSupplier(() -> bearer(accessToken.get()));
    this.fixedHeaderNames = Set.of("Authorization");
  }

  private static Map<String, String> bearer(String token) {
    return Map.of("Authorization", "Bearer " + token);
  }

  public NettyHttpClient(reactor.netty.http.client.HttpClient nettyHttpClient, String clientId, String clientSecret) {
    this.nettyHttpClient = nettyHttpClient;
    this.fixedHeaders = _ -> Mono.just(Map.of("Authorization", "Basic " + Base64.getEncoder().encodeToString((clientId + ":" + clientSecret).getBytes())));
    this.fixedHeaderNames = Set.of("Authorization");
  }

  /// `Authorization`, if the client authenticates with an access token or HTTP Basic, and otherwise none
  @Override
  public Set<String> fixedHeaders() {
    return fixedHeaderNames;
  }

  /// The fixed headers, e.g. with the access token, are made when the response is subscribed to, as reactor-netty
  /// adds headers to its client straight away. The first access token is waited for until shortly before `maxWait`,
  /// counted from then, has passed. If no access token could be had, the request isn't sent, which is told as an
  /// [AccessTokenUnavailableException].
  @Override
  public Mono<HttpResponse<byte[]>> exchange(HttpRequest<byte[]> message, Duration maxWait) {
    return Mono.defer(() -> fixedHeaders.apply(maxWait))
        .onErrorMap(AccessTokenUnavailableException::new)
        .flatMap(fixed -> exchange(message, fixed));
  }

  private Mono<HttpResponse<byte[]>> exchange(HttpRequest<byte[]> message, Map<String, String> fixed) {
    long t0 = System.nanoTime();
    return nettyHttpClient
        .headers(h -> {
          message.headers().forEach(h::add);
          fixed.forEach(h::add);
        })
        .request(switch (message.method()) {
          case GET -> HttpMethod.GET;
          case POST -> HttpMethod.POST;
          case PUT -> HttpMethod.PUT;
          case DELETE -> HttpMethod.DELETE;
        })
        .uri(message.uri())
        .send(message.body() == null ? Mono.empty() : Mono.just(Unpooled.wrappedBuffer((message.body()))))
        .response((httpClientResponse, buf) -> buf.aggregate().asByteArray()
            .map(body -> new HttpResponse<>(
                    httpClientResponse.status().code(),
                    httpClientResponse.status().reasonPhrase(),
                    Headers.ofResponseEntries(httpClientResponse.responseHeaders().entries()),
                    body
                )
            )
          .defaultIfEmpty(new HttpResponse<>(
              httpClientResponse.status().code(),
              httpClientResponse.status().reasonPhrase(),
              Headers.ofResponseEntries(httpClientResponse.responseHeaders().entries())
          ))
        )
        .single()
        .onErrorMap(
            io.netty.handler.timeout.TimeoutException.class,
            t -> new TimeoutException(Duration.ofNanos(System.nanoTime() - t0), t)
        )
        .onErrorMap(
            io.netty.handler.timeout.ReadTimeoutException.class,
            t -> new TimeoutException(Duration.ofNanos(System.nanoTime() - t0), t)
        )
        .onErrorMap(NettyHttpClient::classified);
  }

  /// The failure as [ExchangeFailures#classified(Throwable, java.util.function.Predicate)] tells it, with the failures
  /// of Netty before which nothing is sent: a peer which doesn't speak TLS ([NotSslRecordException]), and no connection
  /// had from reactor-netty's pool, as none was free in time or too many requests waited for one
  static Throwable classified(Throwable failure) {
    return ExchangeFailures.classified(
        failure,
        t -> t instanceof NotSslRecordException
            || t instanceof PoolAcquireTimeoutException
            || t instanceof PoolAcquirePendingLimitException
    );
  }

}
