package com.github.thxmasj.backend.http.outbox;

import com.github.thxmasj.backend.http.Headers;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpResponse;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http2.Http2Error;
import io.netty.handler.codec.http2.Http2GoAwayFrame;
import io.netty.handler.codec.http2.Http2ResetFrame;
import io.netty.handler.codec.http2.Http2StreamChannel;
import io.netty.handler.codec.http2.HttpConversionUtil.ExtensionHeaderNames;
import io.netty.handler.ssl.NotSslRecordException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;
import java.util.function.Supplier;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.netty.http.client.HttpClientResponse;
// The exceptions reactor-netty's pool fails an acquire with, as it is: shaded, but exported (in its OSGi manifest, and
// as an automatic module), and with no public type which tells them apart. A version moving them breaks the build, and
// one wrapping them instead fails PoolExhaustedTest, which runs a real pool.
import reactor.netty.internal.shaded.reactor.pool.PoolAcquirePendingLimitException;
import reactor.netty.internal.shaded.reactor.pool.PoolAcquireTimeoutException;

public class NettyHttpClient implements HttpClient {

  private final reactor.netty.http.client.HttpClient nettyHttpClient;
  /// How long before the time a request may wait has passed it gives up waiting for an access token, so that
  /// the caller, e.g. the action of an outbox request, is told the token is missing before it gives up itself
  private static final Duration TOKEN_WAIT_MARGIN = Duration.ofMillis(500);

  /// The fixed headers of a request, given the request, e.g. for a DPoP proof of its method and URL, and how long it
  /// may wait for them
  private final BiFunction<HttpRequest<byte[]>, Duration, Mono<Map<String, String>>> fixedHeaders;
  private final Set<String> fixedHeaderNames;
  /// Whether a request is to be sent once more, with new fixed headers, given its response: one refused for want of a
  /// DPoP nonce, which the response gave
  private final BiPredicate<HttpRequest<byte[]>, HttpResponse<byte[]>> sendAgain;

  public NettyHttpClient(reactor.netty.http.client.HttpClient nettyHttpClient) {
    this.nettyHttpClient = nettyHttpClient;
    this.fixedHeaders = (_, _) -> Mono.just(Map.of());
    this.fixedHeaderNames = Set.of();
    this.sendAgain = (_, _) -> false;
  }

  /// A client which sends the token the supplier fetched last. While the supplier has no token which hasn't expired, as
  /// it hasn't fetched one yet or is fetching the next one, a request waits for one, without blocking, until shortly
  /// before the time it may wait has passed (see [#exchange]). A request without a token isn't sent.
  ///
  /// A token bound by DPoP, of a supplier built with [AccessTokenSupplier.Builder#dpop()], is sent as
  /// `Authorization: DPoP <token>`, with a new proof in the `DPoP` header, of the method and URL of the request and the
  /// hash of the token, each time a request is sent, also when an outbox sends it again. A request refused with a 401
  /// and the error `use_dpop_nonce` is sent once more at once, with a proof of the nonce the server gave, which the
  /// proofs of the next requests to the server have too. Other tokens are sent as bearer tokens.
  public NettyHttpClient(reactor.netty.http.client.HttpClient nettyHttpClient, AccessTokenSupplier accessToken) {
    this(nettyHttpClient, (Supplier<String>) accessToken);
  }

  /// A client which sends the token the supplier gives. The supplier may block, so it is called on a thread of its own,
  /// and a request gives up waiting for it shortly before the time it may wait has passed, as with an
  /// [AccessTokenSupplier]. A request with no time left to wait for it calls it at once, as one with an
  /// [AccessTokenSupplier] takes the token it has, rather than give up before it could give one. A request without a
  /// token isn't sent.
  ///
  /// A supplier which is an [AccessTokenSupplier] is used as by
  /// [#NettyHttpClient(reactor.netty.http.client.HttpClient, AccessTokenSupplier)], whatever type it is given as, so
  /// that a token bound by DPoP is sent with a proof.
  public NettyHttpClient(reactor.netty.http.client.HttpClient nettyHttpClient, Supplier<String> accessToken) {
    this.nettyHttpClient = nettyHttpClient;
    if (accessToken instanceof AccessTokenSupplier supplier) {
      this.fixedHeaders = (request, maxWait) ->
          supplier.authorization(request.method(), request.uri(), maxWait.minus(TOKEN_WAIT_MARGIN));
      this.fixedHeaderNames = supplier.dpop() ? Set.of("Authorization", "DPoP") : Set.of("Authorization");
      this.sendAgain = (request, response) -> supplier.nonceRequired(request.uri(), response);
      return;
    }
    this.sendAgain = (_, _) -> false;
    this.fixedHeaders = (_, maxWait) -> {
      Duration wait = maxWait.minus(TOKEN_WAIT_MARGIN);
      Mono<Map<String, String>> supplied = Mono.fromSupplier(() -> bearer(accessToken.get()));
      if (!wait.isPositive())
        return supplied;
      return supplied
          .subscribeOn(Schedulers.boundedElastic())
          .timeout(
              wait,
              Mono.error(() -> new AccessTokenSupplier.AccessFailed("No access token supplied within " + maxWait))
          );
    };
    this.fixedHeaderNames = Set.of("Authorization");
  }

  private static Map<String, String> bearer(String token) {
    return Map.of("Authorization", "Bearer " + token);
  }

  public NettyHttpClient(reactor.netty.http.client.HttpClient nettyHttpClient, String clientId, String clientSecret) {
    this.nettyHttpClient = nettyHttpClient;
    this.sendAgain = (_, _) -> false;
    this.fixedHeaders = (_, _) -> Mono.just(Map.of("Authorization", "Basic " + Base64.getEncoder().encodeToString((clientId + ":" + clientSecret).getBytes())));
    this.fixedHeaderNames = Set.of("Authorization");
  }

  /// `Authorization`, if the client authenticates with an access token or HTTP Basic, and `DPoP` too if its access
  /// tokens are bound by DPoP, and otherwise none
  @Override
  public Set<String> fixedHeaders() {
    return fixedHeaderNames;
  }

  /// The fixed headers, e.g. with the access token, are made when the response is subscribed to, as reactor-netty
  /// adds headers to its client straight away. An access token is waited for until shortly before `maxWait`, counted
  /// from then, has passed. If no access token could be had, the request isn't sent, which is told as an
  /// [NoAccessTokenException]. A request refused for want of a DPoP nonce is sent once more, with new fixed headers,
  /// waited for for what is left of `maxWait`, and its response is the one given.
  @Override
  public Mono<HttpResponse<byte[]>> exchange(HttpRequest<byte[]> message, Duration maxWait) {
    return Mono.defer(() -> {
      long start = System.nanoTime();
      return send(message, maxWait).flatMap(response -> sendAgain.test(message, response)
          ? send(message, maxWait.minusNanos(System.nanoTime() - start))
          : Mono.just(response)
      );
    });
  }

  private Mono<HttpResponse<byte[]>> send(HttpRequest<byte[]> message, Duration maxWait) {
    return Mono.defer(() -> fixedHeaders.apply(message, maxWait))
        .onErrorMap(NoAccessTokenException::new)
        .flatMap(fixed -> exchange(message, fixed));
  }

  private Mono<HttpResponse<byte[]>> exchange(HttpRequest<byte[]> message, Map<String, String> fixed) {
    long t0 = System.nanoTime();
    // Set just before the request is written, once the connection is made and its TLS handshake is done
    var requestStarted = new AtomicBoolean();
    // Set if the server, speaking HTTP/2, tells that it hasn't processed the request
    var notProcessed = new AtomicBoolean();
    return nettyHttpClient
        .doOnRequest((_, connection) -> {
          requestStarted.set(true);
          // A stream of HTTP/2 has a channel of its own, which a connection of HTTP/1.1, used again by later requests,
          // doesn't
          if (connection.channel() instanceof Http2StreamChannel stream)
            stream.pipeline().addFirst(new NotProcessed(notProcessed));
        })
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
                    headers(httpClientResponse),
                    body
                )
            )
          .defaultIfEmpty(new HttpResponse<>(
              httpClientResponse.status().code(),
              httpClientResponse.status().reasonPhrase(),
              headers(httpClientResponse)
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
        .onErrorMap(failure -> classified(failure, requestStarted.get() && !notProcessed.get()));
  }

  /// The version reactor-netty gives a response of HTTP/2
  private static final HttpVersion HTTP_2 = HttpVersion.valueOf("HTTP/2.0");

  /// The headers Netty adds to a response of HTTP/2 it turns into one of HTTP/1.1, e.g. `x-http2-stream-id`
  private static final List<String> HTTP2_EXTENSION_HEADERS =
      Arrays.stream(ExtensionHeaderNames.values()).map(name -> name.text().toString()).toList();

  /// The headers of the response, the same whether it came in HTTP/1.1 or HTTP/2
  private static Headers headers(HttpClientResponse response) {
    var entries = response.responseHeaders().entries();
    if (!response.version().equals(HTTP_2))
      return Headers.ofResponseEntries(entries);
    return Headers.ofResponseEntries(entries.stream()
        .filter(e -> HTTP2_EXTENSION_HEADERS.stream().noneMatch(name -> name.equalsIgnoreCase(e.getKey())))
        .toList());
  }

  /// Tells whether the server, speaking HTTP/2, has said that it hasn't processed the request of a stream, so that
  /// it may be sent again (RFC 9113 section 8.7): by resetting the stream with `REFUSED_STREAM`, or by going away
  /// before the stream, which Netty tells the streams it hasn't processed only. reactor-netty tells either as the
  /// stream closed before the response.
  private static final class NotProcessed extends ChannelInboundHandlerAdapter {

    private final AtomicBoolean notProcessed;

    NotProcessed(AtomicBoolean notProcessed) {
      this.notProcessed = notProcessed;
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object event) throws Exception {
      if (event instanceof Http2ResetFrame reset && reset.errorCode() == Http2Error.REFUSED_STREAM.code()
          || event instanceof Http2GoAwayFrame)
        notProcessed.set(true);
      super.userEventTriggered(ctx, event);
    }

  }

  /// The failure as [ExchangeFailures#classified(Throwable, java.util.function.Predicate, boolean)] tells it, with the
  /// failures of Netty before which nothing is sent: a peer which doesn't speak TLS ([NotSslRecordException]), and no
  /// connection had from reactor-netty's pool, as none was free in time or too many requests waited for one
  ///
  /// @param requestStarted whether the request may have started being written
  static Throwable classified(Throwable failure, boolean requestStarted) {
    return ExchangeFailures.classified(
        failure,
        t -> t instanceof NotSslRecordException
            || t instanceof PoolAcquireTimeoutException
            || t instanceof PoolAcquirePendingLimitException,
        requestStarted
    );
  }

}
