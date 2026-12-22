package com.github.thxmasj.backend.http.outbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpRequest.Method;
import com.github.thxmasj.backend.http.HttpResponse;
import com.github.thxmasj.backend.http.outbox.HttpClient.ConnectionDroppedException;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http2.DefaultHttp2GoAwayFrame;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame;
import io.netty.handler.codec.http2.DefaultHttp2ResetFrame;
import io.netty.handler.codec.http2.Http2Error;
import io.netty.handler.codec.http2.Http2Exception;
import io.netty.handler.codec.http2.Http2FrameCodec;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2HeadersFrame;
import io.netty.handler.codec.http2.Http2MultiplexHandler;
import io.netty.handler.codec.http2.Http2StreamChannel;
import io.netty.handler.codec.http2.Http2StreamChannelBootstrap;
import io.netty.handler.codec.http2.Http2SecurityUtil;
import io.netty.handler.codec.http2.Http2Settings;
import io.netty.handler.ssl.ApplicationProtocolConfig;
import io.netty.handler.ssl.ApplicationProtocolConfig.Protocol;
import io.netty.handler.ssl.ApplicationProtocolConfig.SelectedListenerFailureBehavior;
import io.netty.handler.ssl.ApplicationProtocolConfig.SelectorFailureBehavior;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.ApplicationProtocolNegotiationHandler;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SupportedCipherSuiteFilter;
import io.netty.util.ReferenceCountUtil;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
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

  /// A server which would choose HTTP/2 with any cipher, also one HTTP/2 doesn't allow, which it may then refuse it
  /// with
  private DisposableServer laxServer() {
    // Netty's context rather than reactor-netty's spec of HTTP/2, which allows only the ciphers HTTP/2 does
    SslContext ssl;
    try {
      ssl = SslContextBuilder.forServer(new ByteArrayInputStream(certificate), new ByteArrayInputStream(key))
          // A cipher of CBC, which HTTP/2 doesn't allow and Netty's defaults leave out, as well as those of AEAD
          .ciphers(List.of(
              "TLS_ECDHE_ECDSA_WITH_AES_128_CBC_SHA256",
              "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256",
              "TLS_AES_128_GCM_SHA256"
          ))
          .applicationProtocolConfig(new ApplicationProtocolConfig(
              Protocol.ALPN,
              SelectorFailureBehavior.NO_ADVERTISE,
              SelectedListenerFailureBehavior.ACCEPT,
              ApplicationProtocolNames.HTTP_2,
              ApplicationProtocolNames.HTTP_1_1
          ))
          .build();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
    var bound = HttpServer.create()
        .host("127.0.0.1")
        .port(0)
        .protocol(HttpProtocol.H2, HttpProtocol.HTTP11)
        .secure(spec -> spec.sslContext(ssl))
        .handle((request, response) -> response.sendString(Mono.just(request.version().text())))
        .bindNow();
    closing.add(bound::disposeNow);
    return bound;
  }

  /// A client speaking HTTP/2 offers only the ciphers HTTP/2 allows, so it doesn't reach a server which has only
  /// others, which takes a client speaking HTTP/1.1 only
  @Test
  void serverWithOnlyACipherHttp2DoesntAllowTakesAClientSpeakingHttp11Only() throws Exception {
    byte[] rsaCertificate;
    byte[] rsaKey;
    try (var c = resource("tls/rsa-server-certificate.pem"); var k = resource("tls/rsa-server-key.pem")) {
      rsaCertificate = c.readAllBytes();
      rsaKey = k.readAllBytes();
    }
    var server = HttpServer.create()
        .host("127.0.0.1")
        .port(0)
        .protocol(HttpProtocol.HTTP11)
        .secure(ssl -> ssl.sslContext(
            Http11SslContextSpec.forServer(new ByteArrayInputStream(rsaCertificate), new ByteArrayInputStream(rsaKey))
                .configure(b -> b.protocols("TLSv1.2").ciphers(List.of("TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA")))
        ))
        .handle((request, response) -> response.sendString(Mono.just(request.version().text())))
        .bindNow();
    closing.add(server::disposeNow);
    var rsaX509 = (X509Certificate) CertificateFactory.getInstance("X.509")
        .generateCertificate(new ByteArrayInputStream(rsaCertificate));
    var http2 = new NettyHttpClient(new NettyHttpClientBuilder()
        .responseTimeout(Duration.ofSeconds(5))
        .serverTrustCertificate(rsaX509)
        .build());
    var e = assertThrows(RuntimeException.class, () -> version(http2, server, "https"));
    assertInstanceOf(ConnectException.class, e.getCause(), e::toString);

    var http11 = new NettyHttpClient(new NettyHttpClientBuilder()
        .responseTimeout(Duration.ofSeconds(5))
        .serverTrustCertificate(rsaX509)
        .http11Only()
        .build());
    assertEquals("HTTP/1.1", version(http11, server, "https"));
  }

  /// A client given TLS protocols and ciphers which HTTP/2 allows speaks it
  @Test
  void clientGivenTlsSettingsHttp2AllowsSpeaksHttp2() {
    var client = new NettyHttpClient(builder()
        .tlsProtocols(List.of("TLSv1.2", "TLSv1.3"))
        .tlsCiphers(List.of("TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256", "TLS_AES_128_GCM_SHA256"))
        .build());
    assertEquals("HTTP/2.0", version(client, laxServer(), "https"));
  }

  /// A client given a cipher HTTP/2 doesn't allow isn't built unless it speaks HTTP/1.1 only, rather than let a server
  /// choose HTTP/2 with it, or speak HTTP/1.1 only unasked
  @Test
  void clientGivenACipherHttp2DoesntAllowSpeaksHttp11Only() {
    var e = assertThrows(IllegalArgumentException.class, () -> builder()
        .tlsProtocols(List.of("TLSv1.2"))
        .tlsCiphers(List.of("TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256", "TLS_ECDHE_ECDSA_WITH_AES_128_CBC_SHA256"))
        .build());
    assertTrue(e.getMessage().contains("TLS_ECDHE_ECDSA_WITH_AES_128_CBC_SHA256"), e::getMessage);
    assertFalse(e.getMessage().contains("GCM"), e::getMessage);
    assertTrue(e.getMessage().contains("http11Only()"), e::getMessage);
    var client = new NettyHttpClient(builder()
        .tlsProtocols(List.of("TLSv1.2"))
        .tlsCiphers(List.of("TLS_ECDHE_ECDSA_WITH_AES_128_CBC_SHA256"))
        .http11Only()
        .build());
    assertEquals("HTTP/1.1", version(client, laxServer(), "https"));
  }

  /// The ciphers HTTP/2 allows are those RFC 9113 doesn't prohibit: of TLS 1.3, or with an ephemeral key exchange and
  /// AEAD, also those Netty doesn't offer for HTTP/2
  @Test
  void ciphersHttp2AllowsAreThoseRfc9113DoesntProhibit() {
    for (var allowed : List.of(
        "TLS_AES_128_GCM_SHA256",
        "TLS_CHACHA20_POLY1305_SHA256",
        "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256",
        "TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256",
        "TLS_DHE_RSA_WITH_AES_128_GCM_SHA256",
        "TLS_DHE_RSA_WITH_AES_256_CCM_8",
        "TLS_DHE_PSK_WITH_AES_128_GCM_SHA256",
        "TLS_AES_128_CCM_SHA256",
        "TLS_ECCPWD_WITH_AES_128_GCM_SHA256",
        "TLS_EMPTY_RENEGOTIATION_INFO_SCSV",
        "TLS_FALLBACK_SCSV"
    ))
      assertTrue(NettyHttpClientBuilder.allowedByHttp2(allowed), allowed);
    for (var prohibited : List.of(
        "TLS_RSA_WITH_AES_128_GCM_SHA256",
        "TLS_ECDH_ECDSA_WITH_AES_128_GCM_SHA256",
        "TLS_PSK_WITH_AES_128_GCM_SHA256",
        "TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA",
        "TLS_ECDHE_ECDSA_WITH_AES_128_CBC_SHA256",
        "TLS_DHE_RSA_WITH_AES_128_CBC_SHA256",
        "TLS_ECDHE_RSA_WITH_3DES_EDE_CBC_SHA",
        "SSL_RSA_WITH_3DES_EDE_CBC_SHA",
        "TLS_DH_anon_WITH_AES_128_GCM_SHA256",
        "TLS_ECDH_anon_WITH_AES_128_CBC_SHA",
        "SSL_DH_anon_WITH_3DES_EDE_CBC_SHA",
        // Not by their standard names, so not checked, whether allowed or not
        "ECDHE-RSA-AES128-GCM-SHA256",
        "DHE-RSA-AES128-CCM",
        "AES128-CCM8",
        "ADH-AES128-SHA"
    ))
      assertFalse(NettyHttpClientBuilder.allowedByHttp2(prohibited), prohibited);
    // Allowed, though Netty doesn't offer it for HTTP/2
    builder().tlsCiphers(List.of("TLS_DHE_RSA_WITH_AES_128_GCM_SHA256")).build();
  }

  /// What marks a server as requiring HTTP/1.1 in a client, which a connection to the server holds, is the same for the
  /// same client and server, and holds the client weakly, so that the connection doesn't keep a client no longer used
  @Test
  void markerOfAServerHoldsItsClientWeakly() throws InterruptedException {
    var client = new NettyHttpClient(builder().build());
    var marker = new NettyHttpClient.Http11Marker(client, "https://localhost:443");
    assertEquals(marker, new NettyHttpClient.Http11Marker(client, "https://localhost:443"));
    assertNotEquals(marker, new NettyHttpClient.Http11Marker(client, "https://localhost:8443"));
    assertNotEquals(marker, new NettyHttpClient.Http11Marker(new NettyHttpClient(builder().build()), "https://localhost:443"));
    client = null;
    for (int i = 0; i < 100 && !marker.cleared(); i++) {
      System.gc();
      Thread.sleep(10);
    }
    assertTrue(marker.cleared());
    marker.run();
  }

  /// So is one given a TLS protocol HTTP/2 doesn't allow
  @Test
  void clientGivenATlsProtocolHttp2DoesntAllowSpeaksHttp11Only() {
    var e = assertThrows(IllegalArgumentException.class, () -> builder().tlsProtocols(List.of("TLSv1.1", "TLSv1.2")).build());
    assertTrue(e.getMessage().contains("[TLSv1.1]"), e::getMessage);
    var client = new NettyHttpClient(builder().tlsProtocols(List.of("TLSv1.1", "TLSv1.2")).http11Only().build());
    assertEquals("HTTP/1.1", version(client, laxServer(), "https"));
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

  /// A server which requires HTTP/1.1 for a request, and resets its stream with `HTTP_1_1_REQUIRED`, may have
  /// processed it, so it is told as a dropped connection, and the next requests to the server are sent in HTTP/1.1,
  /// with what was added to the client after it was built
  @Test
  void serverWhichRequiresHttp11IsSentTheNextRequestsInIt() {
    var server = HttpServer.create()
        .host("127.0.0.1")
        .port(0)
        .protocol(HttpProtocol.H2, HttpProtocol.HTTP11)
        .secure(ssl -> ssl.sslContext(Http2SslContextSpec.forServer(new ByteArrayInputStream(certificate), new ByteArrayInputStream(key))))
        .handle((request, response) -> {
          if (request.version().text().equals("HTTP/2.0") && request.uri().equals("/certificate")) {
            request.withConnection(c -> c.channel().writeAndFlush(new DefaultHttp2ResetFrame(Http2Error.HTTP_1_1_REQUIRED)));
            return Mono.never();
          }
          return response.sendString(Mono.just(request.version().text() + " " + request.requestHeaders().get("x-added")));
        })
        .bindNow();
    closing.add(server::disposeNow);
    var client = new NettyHttpClient(builder().build().headers(h -> h.set("x-added", "yes")));
    String url = "https://127.0.0.1:" + server.port();
    assertEquals("HTTP/2.0 yes", new String(get(client, url + "/").body()));

    var e = assertThrows(RuntimeException.class, () -> get(client, url + "/certificate"));
    var dropped = assertInstanceOf(ConnectionDroppedException.class, e);
    assertTrue(dropped.getMessage().contains("HTTP_1_1_REQUIRED"), dropped::getMessage);

    assertEquals("HTTP/1.1 yes", new String(get(client, url + "/certificate").body()));
    assertEquals("HTTP/1.1 yes", new String(get(client, url + "/").body()));
  }

  /// A server of HTTP/2 and HTTP/1.1 which, in HTTP/2, goes away as it requires HTTP/1.1, with the request's stream
  /// as the last one it processes, which Netty doesn't tell the stream of: before it answers, or after
  private DisposableServer goingAwayServer(boolean afterAnswering) {
    var server = HttpServer.create()
        .host("127.0.0.1")
        .port(0)
        .protocol(HttpProtocol.H2, HttpProtocol.HTTP11)
        .secure(ssl -> ssl.sslContext(Http2SslContextSpec.forServer(new ByteArrayInputStream(certificate), new ByteArrayInputStream(key))))
        .handle((request, response) -> {
          if (!request.version().text().equals("HTTP/2.0"))
            return response.sendString(Mono.just(request.version().text()));
          var goAway = new Runnable[1];
          request.withConnection(c -> goAway[0] = () -> {
            var stream = (Http2StreamChannel) c.channel();
            var connection = stream.parent();
            var codec = connection.pipeline().get(io.netty.handler.codec.http2.Http2ConnectionHandler.class);
            Runnable send = () -> {
              codec.goAway(
                  connection.pipeline().context(codec),
                  stream.stream().id(),
                  Http2Error.HTTP_1_1_REQUIRED.code(),
                  Unpooled.EMPTY_BUFFER,
                  connection.newPromise()
              );
              connection.flush();
            };
            // At once on the event loop, so that it goes before the answer
            if (connection.eventLoop().inEventLoop())
              send.run();
            else
              connection.eventLoop().execute(send);
          });
          if (!afterAnswering)
            goAway[0].run();
          var answer = response.sendString(Mono.just(request.version().text()));
          return afterAnswering ? answer.then().doOnSuccess(_ -> goAway[0].run()) : answer;
        })
        .bindNow();
    closing.add(server::disposeNow);
    return server;
  }

  /// A server which goes away as it requires HTTP/1.1 before it answers is sent the next requests in HTTP/1.1, as soon
  /// as the request ends
  @Test
  void serverWhichGoesAwayAsItRequiresHttp11IsSentTheNextRequestsInIt() {
    var client = new NettyHttpClient(builder().build());
    String url = "https://127.0.0.1:" + goingAwayServer(false).port() + "/";
    // The stream may have been processed, as the server tells, whether or not its response comes before the server
    // closes it
    try {
      assertEquals("HTTP/2.0", new String(get(client, url).body()));
    } catch (ConnectionDroppedException _) {
      // Closed before the response
    }
    assertEquals("HTTP/1.1", new String(get(client, url).body()));
  }

  /// So is one which goes away after it answered, once the exchange has ended, from a connection the pool doesn't give
  /// again
  @Test
  void serverWhichGoesAwayAsItRequiresHttp11AfterAnsweringIsSentTheNextRequestsInIt() throws InterruptedException {
    var client = new NettyHttpClient(builder().build());
    String url = "https://127.0.0.1:" + goingAwayServer(true).port() + "/";
    assertEquals("HTTP/2.0", new String(get(client, url).body()));
    // Time for the server to go away after answering
    Thread.sleep(500);
    assertEquals("HTTP/1.1", new String(get(client, url).body()));
  }

  /// A server which goes away as it requires HTTP/1.1 at once after the preface, which RFC 9113 section 9.2.1 allows
  /// for `INADEQUATE_SECURITY`, is sent the next requests in HTTP/1.1. reactor-netty opens the stream of the first
  /// request as the server's settings come, before the GOAWAY behind them is read: see
  /// [#serverWhichWentAwayAsItRequiresHttp11BeforeTheFirstExchangeIsMarkedByIt()] for a GOAWAY before the stream.
  @Test
  void serverWhichGoesAwayAsItRequiresHttp11BeforeAnyStreamIsSentTheNextRequestsInIt() {
    var server = new GoingAwayAtOnceServer();
    var client = new NettyHttpClient(builder().build());
    try {
      assertEquals("HTTP/1.1", new String(get(client, server.url()).body()));
    } catch (RuntimeException e) {
      // The first request went over HTTP/2, before the server went away
      assertTrue(e.getCause() instanceof ConnectException || e instanceof ConnectionDroppedException, e::toString);
    }
    assertEquals("HTTP/1.1", new String(get(client, server.url()).body()));
    assertEquals("HTTP/1.1", new String(get(client, server.url()).body()));
    assertTrue(server.http2Connections.get() >= 1, "The server was spoken HTTP/2 to");
  }

  /// A server of HTTP/2 and HTTP/1.1, over TLS, which in HTTP/2 goes away with `INADEQUATE_SECURITY` at once after
  /// its settings, and closes the connection, and in HTTP/1.1 answers with the version
  private final class GoingAwayAtOnceServer {

    final AtomicInteger http2Connections = new AtomicInteger();
    private final Channel channel;

    GoingAwayAtOnceServer() {
      SslContext ssl;
      try {
        ssl = SslContextBuilder.forServer(new ByteArrayInputStream(certificate), new ByteArrayInputStream(key))
            .ciphers(Http2SecurityUtil.CIPHERS, SupportedCipherSuiteFilter.INSTANCE)
            .applicationProtocolConfig(new ApplicationProtocolConfig(
                Protocol.ALPN,
                SelectorFailureBehavior.NO_ADVERTISE,
                SelectedListenerFailureBehavior.ACCEPT,
                ApplicationProtocolNames.HTTP_2,
                ApplicationProtocolNames.HTTP_1_1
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
              socket.pipeline().addLast(ssl.newHandler(socket.alloc()), new ApplicationProtocolNegotiationHandler(ApplicationProtocolNames.HTTP_1_1) {
                @Override
                protected void configurePipeline(ChannelHandlerContext ctx, String protocol) {
                  if (ApplicationProtocolNames.HTTP_2.equals(protocol)) {
                    http2Connections.incrementAndGet();
                    ctx.pipeline().addLast(Http2FrameCodecBuilder.forServer().build());
                    ctx.channel().writeAndFlush(new DefaultHttp2GoAwayFrame(Http2Error.INADEQUATE_SECURITY))
                        .addListener(ChannelFutureListener.CLOSE);
                  } else {
                    ctx.pipeline().addLast(new HttpServerCodec(), new HttpObjectAggregator(1024), new ChannelInboundHandlerAdapter() {
                      @Override
                      public void channelRead(ChannelHandlerContext ctx, Object msg) {
                        ReferenceCountUtil.release(msg);
                        var response = new DefaultFullHttpResponse(
                            HttpVersion.HTTP_1_1,
                            HttpResponseStatus.OK,
                            Unpooled.copiedBuffer("HTTP/1.1", StandardCharsets.US_ASCII)
                        );
                        HttpUtil.setContentLength(response, response.content().readableBytes());
                        ctx.writeAndFlush(response);
                      }
                    });
                  }
                }
              });
            }
          })
          .bind("127.0.0.1", 0)
          .syncUninterruptibly()
          .channel();
      closing.add(() -> channel.close().sync());
    }

    String url() {
      return "https://127.0.0.1:" + ((InetSocketAddress) channel.localAddress()).getPort() + "/";
    }

  }

  /// A client's codec of HTTP/2 on an embedded channel, connected to a server's, which has gone away before any
  /// stream if `goneAway`
  private EmbeddedChannel embeddedClient(boolean goneAway) {
    var serverCodec = Http2FrameCodecBuilder.forServer().build();
    var server = new EmbeddedChannel(serverCodec, new ChannelInboundHandlerAdapter());
    var client = new EmbeddedChannel(
        Http2FrameCodecBuilder.forClient().build(),
        new Http2MultiplexHandler(new ChannelInboundHandlerAdapter())
    );
    closing.add(() -> client.finishAndReleaseAll());
    closing.add(() -> server.finishAndReleaseAll());
    // The prefaces and settings
    pump(client, server);
    pump(server, client);
    pump(client, server);
    if (goneAway) {
      serverCodec.goAway(server.pipeline().context(serverCodec), 0, Http2Error.NO_ERROR.code(), Unpooled.EMPTY_BUFFER, server.newPromise());
      server.flush();
      pump(server, client);
    }
    return client;
  }

  private static Http2StreamChannel stream(EmbeddedChannel client) {
    var opened = new Http2StreamChannelBootstrap(client).handler(new ChannelInboundHandlerAdapter()).open();
    client.runPendingTasks();
    return opened.getNow();
  }

  /// Writes the headers of a request on the stream, which opens it
  private static io.netty.channel.ChannelFuture writeRequest(EmbeddedChannel client, Http2StreamChannel stream) {
    var written = stream.writeAndFlush(new DefaultHttp2HeadersFrame(
        new DefaultHttp2Headers().method("GET").scheme("https").authority("localhost").path("/"), true
    ));
    client.runPendingTasks();
    return written;
  }

  /// A stream Netty refuses to open, here as the server has gone away before it, wasn't sent. This runs Netty's
  /// codecs of a client and a server on embedded channels, as reactor-netty's pool doesn't give a connection the
  /// server went away from, so a request meets this only when the server goes away as it is given the connection.
  @Test
  void streamNettyRefusesToOpenWasNotSent() {
    var client = embeddedClient(true);
    var stream = stream(client);
    var notProcessed = new NettyHttpClient.NotProcessed(true, () -> {});
    notProcessed.watch(stream);
    var written = writeRequest(client, stream);

    assertFalse(written.isSuccess());
    assertTrue(notProcessed.reason(new java.io.IOException("Closed")).isPresent());
    // Also from the failure alone
    assertInstanceOf(ConnectException.class, NettyHttpClient.classified(written.cause(), true), written.cause()::toString);
  }

  /// A client's codec of HTTP/2 on an embedded channel, watched from when it is set up with `markerOf`, connected to
  /// a server's, which has gone away with `INADEQUATE_SECURITY` before any stream
  private EmbeddedChannel watchedClientGoneAwayFrom(java.util.function.Function<Channel, Runnable> markerOf) {
    var serverCodec = Http2FrameCodecBuilder.forServer().build();
    var server = new EmbeddedChannel(serverCodec, new ChannelInboundHandlerAdapter());
    var client = new EmbeddedChannel(
        Http2FrameCodecBuilder.forClient().build(),
        new Http2MultiplexHandler(new ChannelInboundHandlerAdapter()),
        new NettyHttpClient.NotProcessed.ConnectionWatch(markerOf)
    );
    closing.add(() -> client.finishAndReleaseAll());
    closing.add(() -> server.finishAndReleaseAll());
    pump(client, server);
    pump(server, client);
    pump(client, server);
    serverCodec.goAway(server.pipeline().context(serverCodec), 0, Http2Error.INADEQUATE_SECURITY.code(), Unpooled.EMPTY_BUFFER, server.newPromise());
    server.flush();
    pump(server, client);
    return client;
  }

  /// A server which goes away from a connection as it requires HTTP/1.1 before any exchange on it is marked so in the
  /// client at once, as the connection is given the client's marker when it is set up, as reactor-netty's pool
  /// doesn't give a connection the server went away from to an exchange
  @Test
  void serverWhichGoesAwayAsItRequiresHttp11BeforeAnyExchangeIsMarkedAtOnce() {
    var marked = new java.util.concurrent.atomic.AtomicBoolean();
    watchedClientGoneAwayFrom(_ -> () -> marked.set(true));
    assertTrue(marked.get());
  }

  /// So is it by an exchange after, of a client whose marker the connection wasn't given
  @Test
  void serverWhichWentAwayAsItRequiresHttp11BeforeTheFirstExchangeIsMarkedByIt() {
    var client = watchedClientGoneAwayFrom(_ -> null);
    var marked = new java.util.concurrent.atomic.AtomicBoolean();
    new NettyHttpClient.NotProcessed(true, () -> marked.set(true)).watch(stream(client));
    assertTrue(marked.get());
  }

  /// A server is the same, by its scheme, host and port, however its URI writes it, also with a host `URI` doesn't
  /// give, and the same as that of a connection to it, by the host and port of TLS
  @Test
  void serverIsTheSameHoweverItIsWritten() throws Exception {
    assertEquals("https://svc_a:8443", NettyHttpClient.server(URI.create("https://svc_a:8443/path")));
    assertNotEquals(NettyHttpClient.server(URI.create("https://svc_a:8443/")), NettyHttpClient.server(URI.create("https://svc_b:8443/")));
    assertEquals("https://api.example.com:443", NettyHttpClient.server(URI.create("HTTPS://API.Example.com/")));
    assertEquals("https://api.example.com:443", NettyHttpClient.server(URI.create("https://user@api.example.com:443/")));
    assertEquals("http://api.example.com:80", NettyHttpClient.server(URI.create("http://api.example.com")));
    assertEquals(NettyHttpClient.server(URI.create("https://[::1]:8443/")), NettyHttpClient.server(URI.create("https://[0:0:0:0:0:0:0:1]:8443/")));
    assertEquals("https://[0:0:0:0:0:0:0:1]:443", NettyHttpClient.server(URI.create("https://[::1]/")));

    var tls = SslContextBuilder.forClient().build().newHandler(io.netty.buffer.ByteBufAllocator.DEFAULT, "API.example.com", 8443);
    var connection = new EmbeddedChannel(tls);
    closing.add(() -> connection.finishAndReleaseAll());
    assertEquals(NettyHttpClient.server(URI.create("https://api.example.com:8443/")), NettyHttpClient.server(connection));
    assertEquals(null, NettyHttpClient.server(new EmbeddedChannel()));
  }

  /// A failure of HTTP/2 Netty raises after the request may have been sent, e.g. as it reset the stream as the server
  /// broke the protocol on it, is a dropped connection, as an I/O failure then is, and a failure before sending is one
  /// of connecting
  @Test
  void failureOfHttp2AfterSendingIsADroppedConnection() {
    var reset = Http2Exception.streamError(3, Http2Error.PROTOCOL_ERROR, "Malformed headers");
    assertInstanceOf(ConnectionDroppedException.class, NettyHttpClient.classified(reset, true));
    assertInstanceOf(ConnectionDroppedException.class, NettyHttpClient.classified(new RuntimeException(reset), true));
    assertInstanceOf(ConnectException.class, NettyHttpClient.classified(reset, false));
    // Not one of HTTP/2 or I/O, as it was
    var other = new IllegalStateException("Other");
    assertEquals(other, NettyHttpClient.classified(other, true));
  }

  /// When reactor-netty sends a request again on another stream, the stream watched last decides
  @Test
  void streamWatchedLastDecides() {
    var refusing = embeddedClient(true);
    var first = stream(refusing);
    var notProcessed = new NettyHttpClient.NotProcessed(true, () -> {});
    notProcessed.watch(first);
    assertFalse(writeRequest(refusing, first).isSuccess());

    var accepting = embeddedClient(false);
    var second = stream(accepting);
    notProcessed.watch(second);
    assertTrue(writeRequest(accepting, second).isSuccess());

    assertEquals(java.util.Optional.empty(), notProcessed.reason(new java.io.IOException("Closed")));
  }

  /// So does an attempt over HTTP/1.1 after a stream, which has no stream to watch
  @Test
  void attemptOverHttp11AfterAStreamDecides() {
    var refusing = embeddedClient(true);
    var stream = stream(refusing);
    var notProcessed = new NettyHttpClient.NotProcessed(true, () -> {});
    notProcessed.watch(stream);
    assertFalse(writeRequest(refusing, stream).isSuccess());
    assertTrue(notProcessed.reason(new java.io.IOException("Closed")).isPresent());

    notProcessed.unwatch();
    assertEquals(java.util.Optional.empty(), notProcessed.reason(new java.io.IOException("Closed")));
  }

  /// A failure other than of I/O or HTTP/2, e.g. a timeout or a failure to make the request, is told as it is, as it
  /// is over HTTP/1.1, also on a stream which wasn't opened
  @Test
  void onlyAFailureOfIoOrHttp2IsToldAsNotProcessed() {
    var client = embeddedClient(false);
    var notProcessed = new NettyHttpClient.NotProcessed(true, () -> {});
    notProcessed.watch(stream(client));
    assertTrue(notProcessed.reason(new java.io.IOException("Closed")).isPresent());
    assertEquals(java.util.Optional.empty(), notProcessed.reason(new IllegalArgumentException("Invalid header")));
    assertEquals(
        java.util.Optional.empty(),
        notProcessed.reason(new HttpClient.TimeoutException(Duration.ofSeconds(1), new java.io.IOException("Timeout")))
    );
  }

  /// Passes what one embedded channel wrote to the other
  private static void pump(EmbeddedChannel from, EmbeddedChannel to) {
    from.runPendingTasks();
    Object written;
    while ((written = from.readOutbound()) != null)
      to.writeInbound(written);
    to.runPendingTasks();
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
