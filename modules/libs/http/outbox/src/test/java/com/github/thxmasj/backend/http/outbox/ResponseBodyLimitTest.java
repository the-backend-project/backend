package com.github.thxmasj.backend.http.outbox;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpRequest.Method;
import com.github.thxmasj.backend.http.HttpResponse;
import io.netty.channel.Channel;
import io.netty.handler.codec.http2.Http2StreamChannel;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.Http2SslContextSpec;
import reactor.netty.http.HttpProtocol;
import reactor.netty.http.server.HttpServer;

/// A client given the most bytes of a response body it takes fails a larger one without reading the rest of it
class ResponseBodyLimitTest {

  private static final int MAX = 1000;
  private static final byte[] CHUNK = new byte[100];

  private static byte[] certificate;
  private static byte[] key;
  private static X509Certificate x509;

  private final List<AutoCloseable> closing = new ArrayList<>();
  /// The bytes of the body the server has sent of its last response
  private final AtomicLong sent = new AtomicLong();
  /// Counted down when the server's last response, or its stream of HTTP/2, is closed
  private volatile CountDownLatch closed = new CountDownLatch(1);
  /// The connection of the server's last response, the parent of its stream in HTTP/2
  private final AtomicReference<Channel> connection = new AtomicReference<>();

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
    return ResponseBodyLimitTest.class.getClassLoader().getResourceAsStream(name);
  }

  /// A server which answers `/endless` with a body which never ends, `/declared` with a `Content-Length` larger than
  /// the client takes and a body which never comes, `/not-modified` with a 304 with a `Content-Length` larger than the
  /// client takes, and `/bytes/N` with a body of N bytes
  private DisposableServer server(boolean h2) {
    var server = HttpServer.create()
        .host("127.0.0.1")
        .port(0)
        .protocol(h2 ? HttpProtocol.H2 : HttpProtocol.HTTP11)
        .handle((request, response) -> {
          var latch = closed;
          request.withConnection(c -> {
            c.onDispose(latch::countDown);
            connection.set(c.channel() instanceof Http2StreamChannel stream ? stream.parent() : c.channel());
          });
          String path = request.path();
          if (path.equals("endless")) {
            sent.set(0);
            return response.sendByteArray(Flux.interval(Duration.ofMillis(1))
                .map(_ -> CHUNK)
                .doOnNext(chunk -> sent.addAndGet(chunk.length)));
          }
          if (path.equals("declared"))
            return response.header("Content-Length", "1000000").sendByteArray(Flux.never());
          if (path.equals("not-modified"))
            return response.status(304).header("Content-Length", "50000").send();
          if (path.startsWith("bytes/"))
            return response.sendByteArray(Mono.just(new byte[Integer.parseInt(path.substring("bytes/".length()))]));
          return response.status(404).send();
        });
    if (h2) {
      server = server.secure(ssl -> ssl.sslContext(
          Http2SslContextSpec.forServer(new ByteArrayInputStream(certificate), new ByteArrayInputStream(key))
      ));
    }
    var bound = server.bindNow();
    closing.add(bound::disposeNow);
    return bound;
  }

  private static NettyHttpClient client(int max) {
    return new NettyHttpClient(new NettyHttpClientBuilder()
        .responseTimeout(Duration.ofSeconds(5))
        .serverTrustCertificate(x509)
        .maxResponseBodySize(max)
        .build());
  }

  private static String url(DisposableServer server, boolean h2, String path) {
    return (h2 ? "https" : "http") + "://127.0.0.1:" + server.port() + "/" + path;
  }

  private static Mono<HttpResponse<byte[]>> get(NettyHttpClient client, String url) {
    return client.exchange(new HttpRequest<>(Method.GET, URI.create(url)), Duration.ofSeconds(5));
  }

  private void fails(NettyHttpClient client, String url) throws InterruptedException {
    var failure = assertThrows(RuntimeException.class, () -> get(client, url).block(Duration.ofSeconds(10)));
    assertInstanceOf(HttpClient.ResponseTooLargeException.class, failure);
    assertTrue(closed.await(5, TimeUnit.SECONDS), "The server's response was not closed");
  }

  /// Over HTTP/1.1 the client closes the connection as soon as the body is larger than it takes, not reading the rest
  @Test
  void bodyLargerThanTheClientTakesClosesTheConnection() throws InterruptedException {
    var server = server(false);
    fails(client(MAX), url(server, false, "endless"));
    assertTrue(sent.get() < 1_000_000, "The server sent " + sent.get() + " bytes");
    assertTrue(waitUntilInactive(connection.get()), "The connection was not closed");
  }

  /// A `Content-Length` larger than the client takes fails at once, without waiting for the body
  @Test
  void contentLengthLargerThanTheClientTakesFailsAtOnce() throws InterruptedException {
    var server = server(false);
    fails(client(MAX), url(server, false, "declared"));
    assertTrue(waitUntilInactive(connection.get()), "The connection was not closed");
  }

  /// A body of as many bytes as the client takes is taken, and one without bytes is none
  @Test
  void bodyOfAsManyBytesAsTheClientTakesIsTaken() {
    var server = server(false);
    var client = client(MAX);
    assertArrayEquals(new byte[MAX], get(client, url(server, false, "bytes/" + MAX)).block(Duration.ofSeconds(10)).body());
    assertNull(get(client, url(server, false, "bytes/0")).block(Duration.ofSeconds(10)).body());
  }

  /// Over HTTP/2 the client resets the stream, leaving the connection to the other requests
  @Test
  void bodyLargerThanTheClientTakesResetsTheStreamOfHttp2() throws InterruptedException {
    var server = server(true);
    var client = client(MAX);
    // A request on the connection first, so that the one which fails and the one after share it
    assertEquals(200, get(client, url(server, true, "bytes/1")).block(Duration.ofSeconds(10)).statusCode());
    var first = connection.get();
    closed = new CountDownLatch(1);
    fails(client, url(server, true, "endless"));
    assertTrue(sent.get() < 1_000_000, "The server sent " + sent.get() + " bytes");
    closed = new CountDownLatch(1);
    fails(client, url(server, true, "declared"));
    assertTrue(first.isActive());
    var response = get(client, url(server, true, "bytes/" + MAX)).block(Duration.ofSeconds(10));
    assertEquals(MAX, response.body().length);
    assertEquals(first, connection.get());
  }

  /// A 304 may have the `Content-Length` of the representation it doesn't send, which isn't the size of its body
  @Test
  void notModifiedWithALargeContentLengthIsTaken() {
    for (boolean h2 : List.of(false, true)) {
      var server = server(h2);
      var response = get(client(MAX), url(server, h2, "not-modified")).block(Duration.ofSeconds(10));
      assertEquals(304, response.statusCode());
      assertNull(response.body());
    }
  }

  @Test
  void negativeSizeIsRefused() {
    assertThrows(IllegalArgumentException.class, () -> new NettyHttpClientBuilder().maxResponseBodySize(-1));
  }

  private static boolean waitUntilInactive(Channel channel) throws InterruptedException {
    return channel.closeFuture().await(5, TimeUnit.SECONDS);
  }

  static {
    Arrays.fill(CHUNK, (byte) 'x');
  }

}
