package com.github.thxmasj.backend.http.outbox;

import com.github.thxmasj.backend.http.Headers;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpResponse;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http2.Http2ConnectionAdapter;
import io.netty.handler.codec.http2.Http2ConnectionHandler;
import io.netty.handler.codec.http2.Http2Error;
import io.netty.handler.codec.http2.Http2Exception;
import io.netty.handler.codec.http2.Http2GoAwayFrame;
import io.netty.handler.codec.http2.Http2ResetFrame;
import io.netty.handler.codec.http2.Http2Stream;
import io.netty.handler.codec.http2.Http2StreamChannel;
import io.netty.handler.codec.http2.StreamBufferingEncoder.Http2ChannelClosedException;
import io.netty.handler.codec.http2.StreamBufferingEncoder.Http2GoAwayException;
import io.netty.handler.codec.http2.HttpConversionUtil.ExtensionHeaderNames;
import io.netty.handler.ssl.NotSslRecordException;
import io.netty.handler.ssl.SslHandler;
import io.netty.util.AttributeKey;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.URI;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.netty.ByteBufFlux;
import reactor.netty.ChannelPipelineConfigurer;
import reactor.netty.NettyPipeline;
import reactor.netty.http.HttpProtocol;
import reactor.netty.http.client.HttpClientResponse;
import reactor.netty.tcp.SslProvider.ProtocolSslContextSpec;
// The exceptions reactor-netty's pool fails an acquire with, as it is: shaded, but exported (in its OSGi manifest, and
// as an automatic module), and with no public type which tells them apart. A version moving them breaks the build, and
// one wrapping them instead fails PoolExhaustedTest, which runs a real pool.
import reactor.netty.internal.shaded.reactor.pool.PoolAcquirePendingLimitException;
import reactor.netty.internal.shaded.reactor.pool.PoolAcquireTimeoutException;

/// Sends requests with reactor-netty, in HTTP/2 or HTTP/1.1 as the client of [NettyHttpClientBuilder] and the server
/// agree on.
///
/// A server which tells that it requires HTTP/1.1, by resetting a stream or going away with `HTTP_1_1_REQUIRED` or
/// `INADEQUATE_SECURITY`, also before any request on the connection, is sent the next requests, also those an outbox
/// sends again, in HTTP/1.1, for as long as the client lives: with the client given, but with the TLS of HTTP/1.1 only
/// a client of [NettyHttpClientBuilder] carries. A server is told by its scheme, host and port, the scheme and host in
/// lower case. A request of a stream the server reset so isn't sent again by the client: it may have been processed,
/// so it is told as a [ConnectionDroppedException].
///
/// A client of [NettyHttpClientBuilder] given [NettyHttpClientBuilder#maxResponseBodySize(int)] fails the exchange of a
/// response body larger than that with a [ResponseTooLargeException], without reading the rest of it.
public class NettyHttpClient implements HttpClient {

  private final reactor.netty.http.client.HttpClient nettyHttpClient;
  /// The client of HTTP/1.1 only of a client of [NettyHttpClientBuilder] speaking HTTP/2, or `null`
  private final reactor.netty.http.client.HttpClient http11;
  /// The servers, as `scheme://host:port`, which told that they require HTTP/1.1
  private final Set<String> http11Servers = ConcurrentHashMap.newKeySet();
  /// The most bytes of a response body the client takes, or `-1` for any number
  private final int maxResponseBodySize;
  /// What marks a server as requiring HTTP/1.1 when the client can't send it HTTP/1.1
  private static final Runnable NO_HTTP11 = () -> {};

  /// Marks the server as requiring HTTP/1.1 in the client, as long as the client lives. Markers of the same client and
  /// server are equal, the client compared by identity, so that a connection to the server, which every exchange on it
  /// gives its marker, holds one for each client. The marker holds the client weakly, so that a connection doesn't keep
  /// a client no longer used, and the connection lets go of the markers of such clients (see [#cleared()]).
  static final class Http11Marker implements Runnable {

    private final WeakReference<NettyHttpClient> client;
    private final String server;
    private final int hash;

    Http11Marker(NettyHttpClient client, String server) {
      this.client = new WeakReference<>(client);
      this.server = server;
      this.hash = 31 * System.identityHashCode(client) + server.hashCode();
    }

    @Override
    public void run() {
      var client = this.client.get();
      if (client != null)
        client.http11Servers.add(server);
    }

    /// Whether the client is gone
    boolean cleared() {
      return client.refersTo(null);
    }

    @Override
    public boolean equals(Object o) {
      if (this == o)
        return true;
      if (!(o instanceof Http11Marker other) || !server.equals(other.server))
        return false;
      var client = this.client.get();
      return client != null && other.client.refersTo(client);
    }

    @Override
    public int hashCode() {
      return hash;
    }

  }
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
    this.nettyHttpClient = watched(nettyHttpClient, this);
    this.http11 = http11(nettyHttpClient);
    this.maxResponseBodySize = maxResponseBodySize(nettyHttpClient);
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
    this.nettyHttpClient = watched(nettyHttpClient, this);
    this.http11 = http11(nettyHttpClient);
    this.maxResponseBodySize = maxResponseBodySize(nettyHttpClient);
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

  /// The client, watching each connection of HTTP/2 from when it is set up for the server requiring HTTP/1.1, which
  /// it marks in `owner`, if it falls back to HTTP/1.1 (see [NotProcessed#watchConnections(NettyHttpClient)])
  private static reactor.netty.http.client.HttpClient watched(
      reactor.netty.http.client.HttpClient client,
      NettyHttpClient owner
  ) {
    return http11(client) != null ? client.doOnChannelInit(NotProcessed.watchConnections(owner)) : client;
  }

  /// The client as it is given, but speaking HTTP/1.1 only, with the TLS of HTTP/1.1 only the client carries, if it is
  /// one of [NettyHttpClientBuilder] speaking HTTP/2, so that it keeps what was added to the client after it was built,
  /// e.g. a proxy, but not other TLS
  private static reactor.netty.http.client.HttpClient http11(reactor.netty.http.client.HttpClient client) {
    return client.configuration().attributes().get(NettyHttpClientBuilder.HTTP11_TLS) instanceof ProtocolSslContextSpec tls
        ? client.protocol(HttpProtocol.HTTP11).secure(ssl -> ssl.sslContext(tls))
        : null;
  }

  /// The most bytes of a response body the client takes, if it is one of [NettyHttpClientBuilder] given it, or `-1`
  private static int maxResponseBodySize(reactor.netty.http.client.HttpClient client) {
    return client.configuration().attributes().get(NettyHttpClientBuilder.MAX_RESPONSE_BODY_SIZE) instanceof Integer max
        ? max
        : -1;
  }

  /// The body of the response, or nothing if it has none. A body larger than the client takes fails with a
  /// [ResponseTooLargeException]: at once if its `Content-Length` tells so, for a response which may have a body, and otherwise as soon as more bytes than
  /// that have come. reactor-netty then stops reading it, closing a connection of HTTP/1.1, or resetting the stream
  /// of HTTP/2, which leaves the connection to the other streams on it.
  private Mono<byte[]> body(HttpClientResponse response, ByteBufFlux body) {
    if (maxResponseBodySize < 0)
      return body.aggregate().asByteArray();
    int max = maxResponseBodySize;
    if (mayHaveBody(response.status().code()) && contentLength(response) > max)
      // Cancelling the body stops reading it, rather than leaving it to reactor-netty to read the rest
      return Mono.<byte[]>error(new ResponseTooLargeException(max)).doOnSubscribe(_ -> body.subscribe().dispose());
    var received = new AtomicLong();
    return body.asByteArray()
        .<byte[]>handle((bytes, sink) -> {
          if (received.addAndGet(bytes.length) > max)
            sink.error(new ResponseTooLargeException(max));
          else
            sink.next(bytes);
        })
        .collectList()
        .filter(parts -> !parts.isEmpty())
        .map(parts -> {
          var whole = new ByteArrayOutputStream((int) received.get());
          parts.forEach(whole::writeBytes);
          return whole.toByteArray();
        });
  }

  /// Whether a response of the status may have a body: not one of 1xx, 204 or 304 (RFC 9110 section 6.4.1), whose
  /// `Content-Length`, which a 304 may have, is that of a representation it doesn't send
  private static boolean mayHaveBody(int status) {
    return status >= 200 && status != 204 && status != 304;
  }

  /// The `Content-Length` of the response, or `-1` if it has none, or one which isn't a number
  private static long contentLength(HttpClientResponse response) {
    String value = response.responseHeaders().get(HttpHeaderNames.CONTENT_LENGTH);
    if (value == null)
      return -1;
    try {
      return Long.parseLong(value.strip());
    } catch (NumberFormatException _) {
      return -1;
    }
  }

  /// The server of the URI, as `scheme://host:port`, the host taken from the authority as it is written, as
  /// reactor-netty takes it, also when it isn't one `URI` gives, e.g. with an underscore
  static String server(URI uri) {
    String hostAndPort = uri.getRawAuthority();
    hostAndPort = hostAndPort.substring(hostAndPort.lastIndexOf('@') + 1);
    int portFrom = hostAndPort.lastIndexOf(':');
    // A colon inside the brackets of an IPv6 address is not the port's
    if (portFrom < hostAndPort.lastIndexOf(']'))
      portFrom = -1;
    String host = portFrom == -1 ? hostAndPort : hostAndPort.substring(0, portFrom);
    int port = portFrom == -1 || portFrom == hostAndPort.length() - 1
        ? "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80
        : Integer.parseInt(hostAndPort.substring(portFrom + 1));
    return server(uri.getScheme(), host, port);
  }

  /// The server, as `scheme://host:port`, of a connection over TLS, from the host and port reactor-netty gives TLS
  /// for SNI, which are those of the request's URI, or `null` for a connection without TLS
  static String server(Channel connection) {
    var tls = connection.pipeline().get(SslHandler.class);
    if (tls == null || tls.engine().getPeerHost() == null)
      return null;
    return server("https", tls.engine().getPeerHost(), tls.engine().getPeerPort());
  }

  /// The server as `scheme://host:port`, with the scheme and host in lower case, and an IPv6 address written the same
  /// way however it is given
  private static String server(String scheme, String host, int port) {
    if (host.startsWith("[") && host.endsWith("]"))
      host = host.substring(1, host.length() - 1);
    if (host.contains(":")) {
      try {
        host = "[" + InetAddress.ofLiteral(host).getHostAddress() + "]";
      } catch (IllegalArgumentException _) {
        host = "[" + host + "]";
      }
    }
    return scheme.toLowerCase(Locale.ROOT) + "://" + host.toLowerCase(Locale.ROOT) + ":" + port;
  }

  private static Map<String, String> bearer(String token) {
    return Map.of("Authorization", "Bearer " + token);
  }

  public NettyHttpClient(reactor.netty.http.client.HttpClient nettyHttpClient, String clientId, String clientSecret) {
    this.nettyHttpClient = watched(nettyHttpClient, this);
    this.http11 = http11(nettyHttpClient);
    this.maxResponseBodySize = maxResponseBodySize(nettyHttpClient);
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
    String server = server(message.uri());
    var client = http11 != null && http11Servers.contains(server) ? http11 : nettyHttpClient;
    // Tells whether a stream of HTTP/2 was sent and processed, and whether the server requires HTTP/1.1
    var notProcessed = new NotProcessed(
        http11 != null,
        http11 == null ? NO_HTTP11 : new Http11Marker(this, server)
    );
    return client
        .doOnRequest((_, connection) -> {
          requestStarted.set(true);
          // A stream of HTTP/2 has a channel of its own, which a connection of HTTP/1.1, used again by later requests,
          // doesn't, and which then has nothing to watch
          if (connection.channel() instanceof Http2StreamChannel stream)
            notProcessed.watch(stream);
          else
            notProcessed.unwatch();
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
        .response((httpClientResponse, buf) -> body(httpClientResponse, buf)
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
        .onErrorMap(failure -> notProcessed.reason(failure)
            .<Throwable>map(reason -> new ConnectException(reason + ": " + failure).initCause(failure))
            .or(() -> notProcessed.http11Required(failure)
                .map(reason -> new ConnectionDroppedException(new IOException(reason, failure))))
            .orElseGet(() -> classified(failure, requestStarted.get())));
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

  /// Tells why the request of a stream of HTTP/2 wasn't sent or processed, if it wasn't, so that it may be sent
  /// again: the stream was never opened, as Netty refused to open it, e.g. after the server went away or as it allowed
  /// no more streams, or the server said that it didn't process it (RFC 9113 section 8.7), by resetting the stream with
  /// `REFUSED_STREAM`, or by going away before the stream, which Netty tells the streams it hasn't processed only.
  /// reactor-netty tells any of them as the stream closed before the response.
  ///
  /// Tells too when the server requires HTTP/1.1: it reset the stream or went away with `HTTP_1_1_REQUIRED` or
  /// `INADEQUATE_SECURITY`. A stream reset so may have been processed, as RFC 9113 promises nothing of it.
  ///
  /// The attempt made last decides, as reactor-netty may send a request again on another stream, or over HTTP/1.1,
  /// e.g. when the connection it was given closed before the request was sent.
  static final class NotProcessed {

    private final boolean fallsBack;
    private final Runnable requiresHttp11;
    private volatile Watch watch;

    /// @param fallsBack     whether the client sends the next requests to a server requiring HTTP/1.1 in HTTP/1.1
    /// @param requiresHttp11 called when the server requires HTTP/1.1
    NotProcessed(boolean fallsBack, Runnable requiresHttp11) {
      this.fallsBack = fallsBack;
      this.requiresHttp11 = requiresHttp11;
    }

    /// Watches the stream, before its request is written, instead of any stream watched before, and its connection
    void watch(Http2StreamChannel stream) {
      var watch = new Watch(stream);
      this.watch = watch;
      stream.pipeline().addFirst(watch);
      if (stream.parent() != null)
        watchConnection(stream.parent(), requiresHttp11);
    }

    /// Set on a connection of HTTP/2 the server went away from as it requires HTTP/1.1
    private static final AttributeKey<Boolean> HTTP11_REQUIRED =
        AttributeKey.valueOf(NettyHttpClient.class, "http11Required");
    /// What marks the server of a connection of HTTP/2 as requiring HTTP/1.1, one for each client the connection was
    /// set up for or has had an exchange of
    private static final AttributeKey<Set<Runnable>> HTTP11_MARKERS =
        AttributeKey.valueOf(NettyHttpClient.class, "http11Markers");

    /// Watches each connection of HTTP/2 of a reactor-netty client, from when it is set up, before the server can go
    /// away from it, e.g. at once after the preface, before any stream (RFC 9113 section 9.2.1). For a client of
    /// [NettyHttpClientBuilder] speaking HTTP/2. A connection set up otherwise, e.g. of HTTP/2 over `http://`, is
    /// watched from its first exchange.
    ///
    /// The connection is given the marker of the client and its server at once, so that a server going away before
    /// any exchange on the connection is marked, also when reactor-netty's pool then doesn't give the connection to an
    /// exchange. The client is held weakly, as reactor-netty's pool may keep the configuration of the client.
    static ChannelPipelineConfigurer watchConnections(NettyHttpClient client) {
      var weakClient = new WeakReference<>(client);
      Function<Channel, Runnable> markerOf = connection -> {
        var server = server(connection);
        var owner = weakClient.get();
        return server == null || owner == null ? null : new Http11Marker(owner, server);
      };
      return (observer, channel, remoteAddress) -> {
        // Not on a stream, whose pipeline has no bridge
        if (channel.pipeline().get(NettyPipeline.ReactiveBridge) != null)
          channel.pipeline().addBefore(NettyPipeline.ReactiveBridge, "http11RequiredWatch", new ConnectionWatch(markerOf));
      };
    }

    /// Watches the connection once it is active: over TLS, reactor-netty tells it once the protocol is negotiated, and
    /// the handlers of HTTP/2 are set up, before the server's frames are read
    static final class ConnectionWatch extends ChannelInboundHandlerAdapter {

      private final Function<Channel, Runnable> markerOf;

      /// @param markerOf what marks the server of a connection as requiring HTTP/1.1, or `null` if nothing is to
      ConnectionWatch(Function<Channel, Runnable> markerOf) {
        this.markerOf = markerOf;
      }

      @Override
      public void channelActive(ChannelHandlerContext ctx) {
        var marker = markerOf.apply(ctx.channel());
        if (marker != null)
          watchConnection(ctx.channel(), marker);
        else
          markers(ctx.channel());
        ctx.fireChannelActive();
        ctx.pipeline().remove(this);
      }

    }

    /// What marks the server of the connection as requiring HTTP/1.1, or `null` if it isn't one of HTTP/2. Made the
    /// first time, it watches the connection for the server going away from it as it requires HTTP/1.1, which Netty
    /// tells only the streams after the last one the server processed: the server is marked at once, whatever the last
    /// stream it processed, also when it goes away after the last exchange on the connection, which the pool doesn't
    /// give again. Netty tells it on the connection's event loop, as it reads it, before what comes after it, e.g. the
    /// response of a stream it processed, so the server is marked before the exchange ends.
    private static Set<Runnable> markers(Channel connection) {
      var markers = connection.attr(HTTP11_MARKERS);
      Set<Runnable> watching = markers.get();
      if (watching != null)
        return watching;
      var codec = connection.pipeline().get(Http2ConnectionHandler.class);
      if (codec == null)
        return null;
      var created = new CopyOnWriteArraySet<Runnable>();
      watching = markers.setIfAbsent(created);
      if (watching != null)
        return watching;
      codec.connection().addListener(new Http2ConnectionAdapter() {
        @Override
        public void onGoAwayReceived(int lastStreamId, long errorCode, ByteBuf debugData) {
          if (requiresHttp11(errorCode)) {
            connection.attr(HTTP11_REQUIRED).set(true);
            created.forEach(Runnable::run);
          }
        }
      });
      return created;
    }

    /// Marks the server as requiring HTTP/1.1 with `requiresHttp11` when it goes away from the connection as it does,
    /// or at once if it went away before
    private static void watchConnection(Channel connection, Runnable requiresHttp11) {
      var watching = markers(connection);
      if (watching == null)
        return;
      watching.removeIf(marker -> marker instanceof Http11Marker http11Marker && http11Marker.cleared());
      watching.add(requiresHttp11);
      // The server may have gone away before
      if (connection.hasAttr(HTTP11_REQUIRED))
        requiresHttp11.run();
    }

    /// Watches no stream, as the request is sent again over HTTP/1.1, whose failures are told as they are
    void unwatch() {
      this.watch = null;
    }

    /// Why the request wasn't sent or processed, if it wasn't, given the failure of the exchange: only an I/O failure,
    /// e.g. the stream closed before the response, or one of HTTP/2, rather than e.g. a timeout or a failure to make
    /// the request, which are told as they are, as they are over HTTP/1.1
    Optional<String> reason(Throwable failure) {
      var watch = this.watch;
      if (watch == null || !closed(failure))
        return Optional.empty();
      return watch.reason();
    }

    /// Why the server reset the stream, if it did so as it requires HTTP/1.1, given the failure of the exchange, as
    /// [#reason(Throwable)] takes it
    Optional<String> http11Required(Throwable failure) {
      var watch = this.watch;
      if (watch == null || !closed(failure))
        return Optional.empty();
      return Optional.ofNullable(watch.http11Required);
    }

    /// Whether the failure is one of I/O or HTTP/2, rather than a timeout
    private static boolean closed(Throwable failure) {
      return !(failure instanceof TimeoutException) && ioOrHttp2(failure);
    }

    /// Whether the failure, or one of its causes, is one of I/O or of HTTP/2
    private static boolean ioOrHttp2(Throwable failure) {
      Throwable t = failure;
      // A cyclic chain of causes is walked only so far
      for (int depth = 0; t != null && depth < 100; t = t.getCause(), depth++)
        if (t instanceof IOException || t instanceof Http2Exception)
          return true;
      return false;
    }

    /// Whether the error code tells that the server requires HTTP/1.1
    private static boolean requiresHttp11(long errorCode) {
      return errorCode == Http2Error.HTTP_1_1_REQUIRED.code() || errorCode == Http2Error.INADEQUATE_SECURITY.code();
    }

    /// Watches one stream
    private final class Watch extends ChannelInboundHandlerAdapter {

      private final Http2StreamChannel stream;
      private volatile String reason;
      private volatile String http11Required;

      Watch(Http2StreamChannel stream) {
        this.stream = stream;
      }

      Optional<String> reason() {
        if (reason != null)
          return Optional.of(reason);
        // Netty keeps the stream it opened, also once it is closed, so a stream which is idle was never opened
        if (stream.stream().state() == Http2Stream.State.IDLE)
          return Optional.of("The stream of HTTP/2 was never opened");
        return Optional.empty();
      }

      @Override
      public void userEventTriggered(ChannelHandlerContext ctx, Object event) throws Exception {
        if (event instanceof Http2ResetFrame reset) {
          if (reset.errorCode() == Http2Error.REFUSED_STREAM.code()) {
            reason = "The server refused the stream (REFUSED_STREAM)";
          } else if (requiresHttp11(reset.errorCode())) {
            http11Required = "The server reset the stream as it requires HTTP/1.1 ("
                + Http2Error.valueOf(reset.errorCode()) + "), " + fallback();
            requiresHttp11.run();
          }
        } else if (event instanceof Http2GoAwayFrame goAway) {
          reason = "The server went away before the stream (GOAWAY with the last stream " + goAway.lastStreamId()
              + " and " + Http2Error.valueOf(goAway.errorCode()) + ")";
          if (requiresHttp11(goAway.errorCode())) {
            reason += ", as it requires HTTP/1.1, " + fallback();
            requiresHttp11.run();
          }
        }
        super.userEventTriggered(ctx, event);
      }

      private String fallback() {
        return fallsBack
            ? "in which the client sends the next requests to it"
            : "to which a client built with NettyHttpClientBuilder falls back, which this one wasn't";
      }

    }

  }

  /// The failure as [ExchangeFailures#classified(Throwable, java.util.function.Predicate, boolean)] tells it, with the
  /// failures of Netty before which nothing is sent: a peer which doesn't speak TLS ([NotSslRecordException]), no
  /// connection had from reactor-netty's pool, as none was free in time or too many requests waited for one, and a
  /// stream of HTTP/2 Netty refused to open (`REFUSED_STREAM`), e.g. as the server went away or allowed no more streams,
  /// or held back and then failed, as the connection closed or the server went away, or any other failure of HTTP/2
  /// before the request was started. Any other failure of HTTP/2 after, e.g. a stream Netty reset as the server broke
  /// the protocol on it, is a [ConnectionDroppedException], as an I/O failure then is.
  ///
  /// @param requestStarted whether the request may have started being written
  static Throwable classified(Throwable failure, boolean requestStarted) {
    var classified = ExchangeFailures.classified(
        failure,
        t -> t instanceof NotSslRecordException
            || t instanceof PoolAcquireTimeoutException
            || t instanceof PoolAcquirePendingLimitException
            || t instanceof Http2Exception e && e.error() == Http2Error.REFUSED_STREAM
            || t instanceof Http2ChannelClosedException
            || t instanceof Http2GoAwayException
            || t instanceof Http2Exception && !requestStarted,
        requestStarted
    );
    // Any other failure of HTTP/2, e.g. a stream Netty reset as the server broke the protocol on it, once the request
    // may have been sent, like any other I/O failure then
    if (!(classified instanceof ConnectException) && !(classified instanceof ConnectionDroppedException)
        && causes(failure).anyMatch(t -> t instanceof Http2Exception))
      return new ConnectionDroppedException(failure);
    return classified;
  }

  /// The failure and its causes, as far as a cyclic chain of causes is walked
  private static Stream<Throwable> causes(Throwable failure) {
    return Stream.iterate(failure, Objects::nonNull, Throwable::getCause).limit(100);
  }

}
