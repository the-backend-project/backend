package com.github.thxmasj.backend.http.outbox;

import io.netty.handler.codec.http2.Http2SecurityUtil;
import io.netty.handler.ssl.SupportedCipherSuiteFilter;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import io.netty.resolver.DefaultAddressResolverGroup;
import io.netty.util.AttributeKey;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import javax.net.ssl.SSLException;
import reactor.netty.http.Http11SslContextSpec;
import reactor.netty.http.Http2SslContextSpec;
import reactor.netty.http.HttpProtocol;
import reactor.netty.http.client.Http2AllocationStrategy;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;
import reactor.netty.tcp.SslProvider.ProtocolSslContextSpec;

/// Builds the reactor-netty client of a [NettyHttpClient]. Over TLS the client speaks HTTP/2 as well as HTTP/1.1, and
/// offers both by ALPN, `h2` first, so that a server which speaks HTTP/2 carries many requests at a time on one
/// connection, and one which doesn't answers in HTTP/1.1. Over `http://`, without ALPN, it speaks HTTP/1.1. A client
/// given TLS protocols or ciphers which HTTP/2 doesn't allow speaks HTTP/1.1 only, as one built with [#http11Only()]
/// does (see [#tlsProtocols(List)] and [#tlsCiphers(List)]).
///
/// A client speaking HTTP/2 has a pool of connections of its own, which opens another connection to a server only
/// when those it has carry as many streams as the server allows, with as many connections to a server as
/// reactor-netty's default pool. reactor-netty's default pool, which every client shares, would open one for a request
/// rather than wait for a stream on one in use. The pool lives as long as the application, as a client is meant to: build
/// one client for all the requests rather than one for each.
///
/// A client speaking HTTP/2 carries the TLS of HTTP/1.1 only, with the same settings, which a [NettyHttpClient] sends
/// the requests to a server with, with the rest of the client as it was given, once the server has told that it requires
/// HTTP/1.1 (see [NettyHttpClient]).
public class NettyHttpClientBuilder {

  /// The TLS of HTTP/1.1 only a client speaking HTTP/2 carries, as an attribute of reactor-netty's client
  static final AttributeKey<ProtocolSslContextSpec> HTTP11_TLS = AttributeKey.valueOf(NettyHttpClientBuilder.class, "http11Tls");

  private Duration responseTimeout;
  private boolean trustServerCertificate;
  private List<X509Certificate> serverTrustCertificates;
  private String clientCertificate;
  private String clientKey;
  private List<String> tlsProtocols;
  private List<String> tlsCiphers;
  private boolean http11Only;

  public NettyHttpClientBuilder responseTimeout(Duration responseTimeout) {
    this.responseTimeout = responseTimeout;
    return this;
  }

  public NettyHttpClientBuilder trustServerCertificate(boolean trustServerCertificate) {
    this.trustServerCertificate = trustServerCertificate;
    return this;
  }

  public NettyHttpClientBuilder serverTrustCertificates(List<X509Certificate> serverTrustCertificates) {
    this.serverTrustCertificates = serverTrustCertificates;
    return this;
  }

  public NettyHttpClientBuilder serverTrustCertificate(X509Certificate serverTrustCertificate) {
    if (serverTrustCertificates == null)
      serverTrustCertificates = List.of(serverTrustCertificate);
    else
      serverTrustCertificates.add(serverTrustCertificate);
    return this;
  }

  public NettyHttpClientBuilder clientCertificateAndKey(String clientCertificate, String clientKey) {
    this.clientCertificate = clientCertificate;
    this.clientKey = clientKey;
    return this;
  }

  /// The TLS protocols the client may use. Given any but `TLSv1.2` and `TLSv1.3`, which are all HTTP/2 allows (RFC 9113
  /// section 9.2), the client speaks HTTP/1.1 only, so that a server doesn't choose HTTP/2 over a protocol it would then
  /// refuse it over
  public NettyHttpClientBuilder tlsProtocols(List<String> tlsProtocols) {
    this.tlsProtocols = tlsProtocols;
    return this;
  }

  /// The TLS ciphers the client may use. Given any but those Netty allows HTTP/2 over by default, ciphers of AEAD with
  /// forward secrecy (RFC 9113 section 9.2.2), the client speaks HTTP/1.1 only, so that a server doesn't choose
  /// HTTP/2 with a cipher it would then refuse it with
  public NettyHttpClientBuilder tlsCiphers(List<String> tlsCiphers) {
    this.tlsCiphers = tlsCiphers;
    return this;
  }

  /// Speak HTTP/1.1 only, and offer only `http/1.1` by ALPN, e.g. to a server whose HTTP/2 misbehaves
  public NettyHttpClientBuilder http11Only() {
    this.http11Only = true;
    return this;
  }

  /// The TLS protocols HTTP/2 allows (RFC 9113 section 9.2)
  private static final Set<String> HTTP2_TLS_PROTOCOLS = Set.of("TLSv1.2", "TLSv1.3");

  /// Whether the client speaks HTTP/2: unless built to speak HTTP/1.1 only, or given TLS protocols or ciphers which
  /// HTTP/2 doesn't allow
  private boolean http2() {
    return !http11Only
        && (tlsProtocols == null || HTTP2_TLS_PROTOCOLS.containsAll(tlsProtocols))
        && (tlsCiphers == null || Http2SecurityUtil.CIPHERS.containsAll(tlsCiphers));
  }

  /// The ciphers a client speaking HTTP/2 offers when not given any: those HTTP/2 allows first, so that a server
  /// choosing HTTP/2 can choose one of them, and then those of a client speaking HTTP/1.1, which a server that doesn't
  /// speak HTTP/2 may need, as RFC 9113 section 9.2.2 lets a client offer. The spec of HTTP/2 offers only the first.
  private static final List<String> HTTP2_CIPHERS_FIRST = http2CiphersFirst();

  private static List<String> http2CiphersFirst() {
    try {
      return Stream.concat(
          Http2SecurityUtil.CIPHERS.stream(),
          Http11SslContextSpec.forClient().sslContext().cipherSuites().stream()
      ).distinct().toList();
    } catch (SSLException e) {
      throw new IllegalStateException("No TLS context of a client of HTTP/1.1", e);
    }
  }

  public HttpClient build() {
    boolean http2 = http2();
    var httpClient = (http2 ? HttpClient.create(http2Pool()) : HttpClient.create())
        .responseTimeout(responseTimeout)
        .resolver(DefaultAddressResolverGroup.INSTANCE);
    var sslContextSpec = sslContextSpec(http2);
    if (http2)
      httpClient = httpClient.protocol(HttpProtocol.HTTP11, HttpProtocol.H2).attr(HTTP11_TLS, sslContextSpec(false));
    return httpClient.secure(ssl -> ssl.sslContext(sslContextSpec));
  }

  /// The TLS of a client speaking HTTP/2, or HTTP/1.1 only. What it offers by ALPN is what the client speaks: offered
  /// h2 by a client which speaks HTTP/1.1 only, a server may choose it and answer in HTTP/2 frames, which the client
  /// would read as HTTP/1.1.
  private ProtocolSslContextSpec sslContextSpec(boolean http2) {
    ProtocolSslContextSpec sslContextSpec = http2 ? Http2SslContextSpec.forClient() : Http11SslContextSpec.forClient();
    if (tlsProtocols != null)
      sslContextSpec.configure(ssl -> ssl.protocols(tlsProtocols));
    if (tlsCiphers != null)
      sslContextSpec.configure(ssl -> ssl.ciphers(tlsCiphers));
    else if (http2)
      sslContextSpec.configure(ssl -> ssl.ciphers(HTTP2_CIPHERS_FIRST, SupportedCipherSuiteFilter.INSTANCE));
    if (trustServerCertificate) {
      sslContextSpec.configure(ssl -> ssl.trustManager(InsecureTrustManagerFactory.INSTANCE));
    } else if (serverTrustCertificates != null) {
      sslContextSpec.configure(ssl -> ssl.trustManager(serverTrustCertificates));
    }
    if (clientCertificate != null) {
      sslContextSpec.configure(ssl -> ssl.keyManager(
          new ByteArrayInputStream(clientCertificate.getBytes(StandardCharsets.UTF_8)),
          new ByteArrayInputStream(clientKey.getBytes(StandardCharsets.UTF_8))
      ));
    }
    return sslContextSpec;
  }

  /// A pool which reuses the connections it has as long as they carry fewer streams than their servers allow, and has
  /// at most as many connections to a server as reactor-netty's default pool, which the strategy limits instead of the
  /// pool's `maxConnections`
  private static ConnectionProvider http2Pool() {
    return ConnectionProvider.builder("netty-http-client")
        .allocationStrategy(Http2AllocationStrategy.builder()
            .strictConnectionReuse(true)
            .maxConnections(ConnectionProvider.DEFAULT_POOL_MAX_CONNECTIONS)
            .build())
        .build();
  }

}
