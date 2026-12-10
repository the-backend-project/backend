package com.github.thxmasj.backend.http;

import com.github.thxmasj.backend.core.Action;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.ssl.NotSslRecordException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import reactor.core.publisher.Mono;
import reactor.netty.internal.shaded.reactor.pool.PoolAcquirePendingLimitException;
import reactor.netty.internal.shaded.reactor.pool.PoolAcquireTimeoutException;
import reactor.util.context.ContextView;

public class NettyHttpClient implements HttpClient {

  private final reactor.netty.http.client.HttpClient nettyHttpClient;
  /// How long a request waits for the first access token, unless it is the request of an action, which waits until
  /// shortly before its timeout passes
  private static final Duration TOKEN_WAIT = Duration.ofSeconds(10);
  /// How long before the timeout of an action its request gives up waiting for the first access token, so that the
  /// action gives the outcome of the missing token before the timeout cancels it
  private static final Duration TOKEN_WAIT_MARGIN = Duration.ofMillis(500);

  /// The fixed headers of a request, from the Reactor context it is sent in
  private final Function<ContextView, Mono<Map<String, String>>> fixedHeaders;
  private final Set<String> fixedHeaderNames;

  public NettyHttpClient(reactor.netty.http.client.HttpClient nettyHttpClient) {
    this.nettyHttpClient = nettyHttpClient;
    this.fixedHeaders = _ -> Mono.just(Map.of());
    this.fixedHeaderNames = Set.of();
  }

  /// A client which sends the token the supplier fetched last. Until the supplier has fetched its first token, a
  /// request waits for it, without blocking: the request of an action until shortly before the action's timeout passes
  /// (see [Action#deadline]), and another for up to 10 seconds. A request without a token isn't sent (see [#exchange]).
  public NettyHttpClient(reactor.netty.http.client.HttpClient nettyHttpClient, AccessTokenSupplier accessToken) {
    this.nettyHttpClient = nettyHttpClient;
    this.fixedHeaders = context -> accessToken.token(tokenWait(context)).map(NettyHttpClient::bearer);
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

  /// How long a request sent in the context waits for the first access token
  private static Duration tokenWait(ContextView context) {
    return Action.deadline(context)
        .map(deadline -> Duration.between(Instant.now(), deadline).minus(TOKEN_WAIT_MARGIN))
        .orElse(TOKEN_WAIT);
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
  /// adds headers to its client straight away. If no access token could be had, the request isn't sent, which is told
  /// as an [AccessTokenUnavailableException].
  @Override
  public Mono<HttpResponse<byte[]>> exchange(HttpRequest<byte[]> message) {
    return Mono.deferContextual(fixedHeaders::apply)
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
