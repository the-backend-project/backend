package com.github.thxmasj.backend.http.outbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpRequest.Method;
import com.github.thxmasj.backend.http.HttpResponse;
import com.github.thxmasj.backend.http.outbox.HttpClient.ConnectionDroppedException;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame;
import io.netty.handler.codec.http2.DefaultHttp2ResetFrame;
import io.netty.handler.codec.http2.Http2Error;
import io.netty.handler.codec.http2.Http2FrameCodec;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2HeadersFrame;
import io.netty.handler.codec.http2.Http2SecurityUtil;
import io.netty.handler.codec.http2.Http2Settings;
import io.netty.handler.ssl.ApplicationProtocolConfig;
import io.netty.handler.ssl.ApplicationProtocolConfig.Protocol;
import io.netty.handler.ssl.ApplicationProtocolConfig.SelectedListenerFailureBehavior;
import io.netty.handler.ssl.ApplicationProtocolConfig.SelectorFailureBehavior;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SupportedCipherSuiteFilter;
import io.netty.util.ReferenceCountUtil;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.Http11SslContextSpec;
import reactor.netty.http.Http2SslContextSpec;
import reactor.netty.http.HttpProtocol;
import reactor.netty.http.client.Http2AllocationStrategy;
import reactor.netty.http.server.HttpServer;
import reactor.netty.resources.ConnectionProvider;

/// The Netty client speaks HTTP/2 with a server which speaks it, over TLS, and tells the failures of a stream apart by
/// whether the server processed its request
class Http2Test {

  private static byte[] certificate;
  private static byte[] key;
  private static X509Certificate x509;

  private final List<AutoCloseable> closing = new ArrayList<>();

  @BeforeAll
  static void readCertificate() throws Exception {
    try (var c = resource("tls/server-certificate.pem"); var k = resource("tls/server-key.pem")) {
      certificate = c.readAllBytes();
      key = k.readAllBytes();
    }
    x509 = (X509Certificate) CertificateFactory.getInstance("X.509")
        .generateCertificate(new ByteArrayInputStream(certificate));
  }

  @AfterEach
  void close() throws Exception {
    for (var c : closing.reversed())
      c.close();
  }

  private static InputStream resource(String name) {
    return Http2Test.class.getClassLoader().getResourceAsStream(name);
  }

  private static NettyHttpClientBuilder builder() {
    return new NettyHttpClientBuilder().responseTimeout(Duration.ofSeconds(5)).serverTrustCertificate(x509);
  }

  private static HttpResponse<byte[]> get(NettyHttpClient client, String url) {
    return client.exchange(new HttpRequest<>(Method.GET, URI.create(url)), Duration.ofSeconds(5))
        .block(Duration.ofSeconds(10));
  }

  /// A server of reactor-netty which answers with the HTTP version of the request
  private DisposableServer server(boolean tls, HttpProtocol... protocols) {
    var server = HttpServer.create()
        .host("127.0.0.1")
        .port(0)
        .protocol(protocols)
        .handle((request, response) -> response.sendString(Mono.just(request.version().text())));
    if (tls) {
      boolean h2 = List.of(protocols).contains(HttpProtocol.H2);
      server = server.secure(ssl -> ssl.sslContext(h2
          ? Http2SslContextSpec.forServer(new ByteArrayInputStream(certificate), new ByteArrayInputStream(key))
          : Http11SslContextSpec.forServer(new ByteArrayInputStream(certificate), new ByteArrayInputStream(key))
      ));
    }
    var bound = server.bindNow();
    closing.add(bound::disposeNow);
    return bound;
  }

  private static String version(NettyHttpClient client, DisposableServer server, String scheme) {
    var response = get(client, scheme + "://127.0.0.1:" + server.port() + "/");
    assertEquals(200, response.statusCode());
    return new String(response.body());
  }

  @Test
  void clientSpeaksHttp2WithAServerWhichSpeaksOnlyHttp2() {
    assertEquals("HTTP/2.0", version(new NettyHttpClient(builder().build()), server(true, HttpProtocol.H2), "https"));
  }

  @Test
  void clientSpeaksHttp2WithAServerWhichPrefersIt() {
    var server = server(true, HttpProtocol.H2, HttpProtocol.HTTP11);
    assertEquals("HTTP/2.0", version(new NettyHttpClient(builder().build()), server, "https"));
  }

  @Test
  void clientSpeaksHttp11WithAServerWhichSpeaksOnlyHttp11() {
    assertEquals("HTTP/1.1", version(new NettyHttpClient(builder().build()), server(true, HttpProtocol.HTTP11), "https"));
  }

  /// Without TLS there is no ALPN to agree on HTTP/2 by, and the client doesn't upgrade to it (h2c)
  @Test
  void clientSpeaksHttp11WithoutTls() {
    var server = server(false, HttpProtocol.HTTP11, HttpProtocol.H2C);
    assertEquals("HTTP/1.1", version(new NettyHttpClient(builder().build()), server, "http"));
  }

  @Test
  void clientBuiltToSpeakOnlyHttp11SpeaksItWithAServerWhichPrefersHttp2() {
    var server = server(true, HttpProtocol.H2, HttpProtocol.HTTP11);
    assertEquals("HTTP/1.1", version(new NettyHttpClient(builder().http11Only().build()), server, "https"));
  }

  /// Netty's own headers of a response of HTTP/2 turned into one of HTTP/1.1, e.g. `x-http2-stream-id`, are not
  /// given, so the headers of a response are the same in either
  @Test
  void responseOfHttp2HasTheHeadersTheServerSent() {
    var server = new RawHttp2Server(Settings.DEFAULT);
    var response = get(new NettyHttpClient(builder().build()), server.url("/ok"));
    assertEquals(200, response.statusCode());
    assertEquals(List.of("x-answer"), response.headers().stream().map(f -> f.name()).toList());
  }

  /// A stream the server refuses wasn't processed (RFC 9113 section 8.7), so the request is told as one not sent
  @Test
  void refusedStreamIsAConnectException() {
    var server = new RawHttp2Server(Settings.DEFAULT);
    assertInstanceOf(ConnectException.class, failure(server.url("/refuse")).getCause());
  }

  /// A server going away before the stream hasn't processed it either
  @Test
  void streamTheServerWentAwayBeforeIsAConnectException() {
    var server = new RawHttp2Server(Settings.DEFAULT);
    assertInstanceOf(ConnectException.class, failure(server.url("/go-away-before")).getCause());
  }

  /// A stream reset otherwise may have been processed
  @Test
  void streamResetOtherwiseIsADroppedConnection() {
    var server = new RawHttp2Server(Settings.DEFAULT);
    assertInstanceOf(ConnectionDroppedException.class, failure(server.url("/reset")));
  }

  /// So may a stream the server went away after, before it answered
  @Test
  void streamTheServerWentAwayAfterIsADroppedConnection() {
    var server = new RawHttp2Server(Settings.DEFAULT);
    assertInstanceOf(ConnectionDroppedException.class, failure(server.url("/go-away-after")));
  }

  @Test
  void connectionClosedBeforeTheResponseIsADroppedConnection() {
    var server = new RawHttp2Server(Settings.DEFAULT);
    assertInstanceOf(ConnectionDroppedException.class, failure(server.url("/close")));
  }

  private RuntimeException failure(String url) {
    var client = new NettyHttpClient(builder().build());
    return assertThrows(RuntimeException.class, () -> get(client, url));
  }

  /// Requests in flight at the same time to a server share one connection
  @Test
  void requestsShareAConnection() {
    var server = new RawHttp2Server(Settings.DEFAULT);
    var client = new NettyHttpClient(builder().build());
    // The first connection is made, and HTTP/2 agreed on, before the others ask for one
    assertEquals(200, get(client, server.url("/ok")).statusCode());
    var statuses = Flux.range(0, 20)
        .flatMap(_ -> client.exchange(new HttpRequest<>(Method.GET, URI.create(server.url("/slow"))), Duration.ofSeconds(5)))
        .map(HttpResponse::statusCode)
        .collectList()
        .block(Duration.ofSeconds(10));
    assertEquals(20, statuses.size());
    assertEquals(1, server.connections.get());
  }

  /// Over HTTP/2 the pool's limit is of connections, each of which carries as many streams at a time as the server
  /// allows: a request which gets no stream in time, or beyond the pending limit, isn't sent
  @Test
  void requestWhichGetsNoStreamFromThePoolIsAConnectException() throws InterruptedException {
    var server = new RawHttp2Server(new Settings(1));
    // As the builder's, with one connection
    var pool = ConnectionProvider.builder("http2-exhausted")
        .allocationStrategy(Http2AllocationStrategy.builder().strictConnectionReuse(true).maxConnections(1).build())
        .pendingAcquireTimeout(Duration.ofMillis(200))
        .pendingAcquireMaxCount(1)
        .build();
    closing.add(() -> pool.disposeLater().block(Duration.ofSeconds(5)));
    var client = new NettyHttpClient(reactor.netty.http.client.HttpClient.create(pool)
        .protocol(HttpProtocol.HTTP11, HttpProtocol.H2)
        .secure(ssl -> ssl.sslContext(Http2SslContextSpec.forClient().configure(b -> b.trustManager(x509)))));
    var request = new HttpRequest<byte[]>(Method.GET, URI.create(server.url("/hang")));
    // Holds the connection's only stream
    Disposable held = client.exchange(request, Duration.ZERO).subscribe(_ -> {}, _ -> {});
    closing.add(held::dispose);
    Thread.sleep(500);
    var timedOut = assertThrows(RuntimeException.class, () -> client.exchange(request, Duration.ZERO).block(Duration.ofSeconds(10)));
    assertInstanceOf(ConnectException.class, timedOut.getCause(), timedOut::toString);
    // Waits for a stream, up to the pending limit of one
    Disposable waiting = client.exchange(request, Duration.ZERO).subscribe(_ -> {}, _ -> {});
    closing.add(waiting::dispose);
    var beyondLimit = assertThrows(RuntimeException.class, () -> client.exchange(request, Duration.ZERO).block(Duration.ofSeconds(10)));
    assertInstanceOf(ConnectException.class, beyondLimit.getCause(), beyondLimit::toString);
    assertEquals(1, server.connections.get());
    assertFalse(held.isDisposed());
  }

  /// The settings a server sends: how many streams it allows at a time on a connection, or `0` for Netty's default
  private record Settings(int maxConcurrentStreams) {
    static final Settings DEFAULT = new Settings(0);
  }

  /// A server of HTTP/2 only, over TLS, made of Netty's frames, so that it can reset a stream or go away as it is
  /// asked by the path of a request:
  ///
  /// - `/ok`: answers 200 with the header `x-answer`
  /// - `/slow`: answers 200 after 200 ms
  /// - `/refuse`: resets the stream with `REFUSED_STREAM`
  /// - `/reset`: resets the stream with `INTERNAL_ERROR`
  /// - `/go-away-before`: goes away before the stream, and closes the connection
  /// - `/go-away-after`: goes away after the stream, and closes the connection
  /// - `/close`: closes the connection
  /// - `/hang`: never answers
  private final class RawHttp2Server {

    final AtomicInteger connections = new AtomicInteger();
    private final Channel channel;

    RawHttp2Server(Settings settings) {
      SslContext ssl;
      try {
        ssl = SslContextBuilder.forServer(new ByteArrayInputStream(certificate), new ByteArrayInputStream(key))
            .ciphers(Http2SecurityUtil.CIPHERS, SupportedCipherSuiteFilter.INSTANCE)
            .applicationProtocolConfig(new ApplicationProtocolConfig(
                Protocol.ALPN,
                SelectorFailureBehavior.NO_ADVERTISE,
                SelectedListenerFailureBehavior.ACCEPT,
                ApplicationProtocolNames.HTTP_2
            ))
            .build();
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
      EventLoopGroup group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
      closing.add(() -> group.shutdownGracefully(0, 1, java.util.concurrent.TimeUnit.SECONDS).sync());
      channel = new ServerBootstrap()
          .group(group)
          .channel(NioServerSocketChannel.class)
          .childHandler(new ChannelInitializer<SocketChannel>() {
            @Override
            protected void initChannel(SocketChannel socket) {
              connections.incrementAndGet();
              var http2Settings = Http2Settings.defaultSettings();
              if (settings.maxConcurrentStreams() > 0)
                http2Settings.maxConcurrentStreams(settings.maxConcurrentStreams());
              // Closes at once when told to, rather than waiting for the streams to end
              var codec = Http2FrameCodecBuilder.forServer()
                  .initialSettings(http2Settings)
                  .gracefulShutdownTimeoutMillis(0)
                  .build();
              socket.pipeline().addLast(ssl.newHandler(socket.alloc()), codec, new Handler(codec));
            }
          })
          .bind("127.0.0.1", 0)
          .syncUninterruptibly()
          .channel();
      closing.add(() -> channel.close().sync());
    }

    String url(String path) {
      return "https://127.0.0.1:" + ((InetSocketAddress) channel.localAddress()).getPort() + path;
    }

    private static final class Handler extends ChannelInboundHandlerAdapter {

      private final Http2FrameCodec codec;

      Handler(Http2FrameCodec codec) {
        this.codec = codec;
      }

      @Override
      public void channelRead(ChannelHandlerContext ctx, Object msg) {
        try {
          if (!(msg instanceof Http2HeadersFrame request))
            return;
          var stream = request.stream();
          switch (request.headers().path().toString()) {
            case "/ok" -> ctx.writeAndFlush(new DefaultHttp2HeadersFrame(
                new DefaultHttp2Headers().status("200").add("x-answer", "yes"), true
            ).stream(stream));
            case "/slow" -> ctx.executor().schedule(
                () -> ctx.writeAndFlush(new DefaultHttp2HeadersFrame(new DefaultHttp2Headers().status("200"), true).stream(stream)),
                200,
                java.util.concurrent.TimeUnit.MILLISECONDS
            );
            case "/refuse" -> ctx.writeAndFlush(new DefaultHttp2ResetFrame(Http2Error.REFUSED_STREAM).stream(stream));
            case "/reset" -> ctx.writeAndFlush(new DefaultHttp2ResetFrame(Http2Error.INTERNAL_ERROR).stream(stream));
            case "/go-away-before" -> goAway(ctx, stream.id() - 2);
            case "/go-away-after" -> goAway(ctx, stream.id());
            case "/close" -> ctx.close();
            default -> {}
          }
        } finally {
          ReferenceCountUtil.release(msg);
        }
      }

      /// Goes away with the last stream it processed, which Netty's frames can't set, and closes the connection
      private void goAway(ChannelHandlerContext ctx, int lastStreamId) {
        codec.goAway(ctx, Math.max(lastStreamId, 0), Http2Error.NO_ERROR.code(), Unpooled.EMPTY_BUFFER, ctx.newPromise())
            .addListener(_ -> ctx.close());
      }

    }

  }

}
