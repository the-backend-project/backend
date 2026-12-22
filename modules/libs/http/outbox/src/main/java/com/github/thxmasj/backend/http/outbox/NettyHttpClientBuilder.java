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
import reactor.netty.http.Http11SslContextSpec;
import reactor.netty.http.Http2SslContextSpec;
import reactor.netty.http.HttpProtocol;
import reactor.netty.http.client.Http2AllocationStrategy;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;
import reactor.netty.tcp.SslProvider.ProtocolSslContextSpec;

/// Builds the reactor-netty client of a [NettyHttpClient]. Over TLS the client speaks HTTP/2 as well as HTTP/1.1, and
/// offers both by ALPN, `h2` first, so that a server which speaks HTTP/2 carries many requests at a time on one
/// connection, and one which doesn't answers in HTTP/1.1. Over `http://`, without ALPN, it speaks HTTP/1.1.
///
/// A client speaking HTTP/2 offers only the TLS protocols and ciphers HTTP/2 allows (RFC 9113 section 9.2), so that a
/// server can't choose HTTP/2 with one it would then refuse it with. It therefore doesn't reach a server which has only
/// others, e.g. ciphers of CBC: that takes a client built with [#http11Only()], which offers them too. Given others, see
/// [#tlsProtocols(List)] and [#tlsCiphers(List)], a client which doesn't speak HTTP/1.1 only isn't built.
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

  /// The TLS protocols the client may use. Any but `TLSv1.2` and `TLSv1.3`, which are all HTTP/2 allows (RFC 9113
  /// section 9.2), take a client which speaks HTTP/1.1 only ([#http11Only()])
  public NettyHttpClientBuilder tlsProtocols(List<String> tlsProtocols) {
    this.tlsProtocols = tlsProtocols;
    return this;
  }

  /// The TLS ciphers the client may use. Any but those Netty allows HTTP/2 over, ciphers of AEAD with forward secrecy
  /// (RFC 9113 section 9.2.2), take a client which speaks HTTP/1.1 only ([#http11Only()])
  public NettyHttpClientBuilder tlsCiphers(List<String> tlsCiphers) {
    this.tlsCiphers = tlsCiphers;
    return this;
  }

  /// Speak HTTP/1.1 only, and offer only `http/1.1` by ALPN, e.g. to a server whose HTTP/2 misbehaves, or one which has
  /// only TLS protocols or ciphers HTTP/2 doesn't allow, which such a client offers too
  public NettyHttpClientBuilder http11Only() {
    this.http11Only = true;
    return this;
  }

  /// The TLS protocols HTTP/2 allows (RFC 9113 section 9.2)
  private static final Set<String> HTTP2_TLS_PROTOCOLS = Set.of("TLSv1.2", "TLSv1.3");

  /// The TLS protocols and ciphers given which HTTP/2 doesn't allow
  private List<String> notAllowedByHttp2() {
    return Stream.concat(
        tlsProtocols == null ? Stream.<String>empty() : tlsProtocols.stream().filter(p -> !HTTP2_TLS_PROTOCOLS.contains(p)),
        tlsCiphers == null ? Stream.<String>empty() : tlsCiphers.stream().filter(c -> !Http2SecurityUtil.CIPHERS.contains(c))
    ).toList();
  }

  /// @throws IllegalArgumentException if the client is given TLS protocols or ciphers HTTP/2 doesn't allow, but isn't
  ///                                  to speak HTTP/1.1 only
  public HttpClient build() {
    boolean http2 = !http11Only;
    var notAllowed = http2 ? notAllowedByHttp2() : List.<String>of();
    if (!notAllowed.isEmpty())
      throw new IllegalArgumentException("TLS protocols or ciphers HTTP/2 doesn't allow, " + notAllowed
          + ", which only a client speaking HTTP/1.1 only offers: build it with http11Only(), or leave them out");
    var httpClient = (http2 ? HttpClient.create(http2Pool()) : HttpClient.create())
        .responseTimeout(responseTimeout)
        .resolver(DefaultAddressResolverGroup.INSTANCE);
    var sslContextSpec = sslContextSpec(http2);
    if (http2)
      httpClient = httpClient.protocol(HttpProtocol.HTTP11, HttpProtocol.H2).attr(HTTP11_TLS, sslContextSpec(false));
    return httpClient.secure(ssl -> ssl.sslContext(sslContextSpec));
  }

  /// The TLS of the client, offering h2 and http/1.1 by ALPN, or http/1.1 only. What it offers by ALPN is what the
  /// client speaks: offered h2 by a client which speaks HTTP/1.1 only, a server may choose it and answer in HTTP/2
  /// frames, which the client would read as HTTP/1.1. A client which doesn't speak HTTP/1.1 only offers the ciphers
  /// HTTP/2 allows, also in the TLS of HTTP/1.1 only it carries, which then differs from its own by ALPN only.
  private ProtocolSslContextSpec sslContextSpec(boolean h2) {
    ProtocolSslContextSpec sslContextSpec = h2 ? Http2SslContextSpec.forClient() : Http11SslContextSpec.forClient();
    if (tlsProtocols != null)
      sslContextSpec.configure(ssl -> ssl.protocols(tlsProtocols));
    if (tlsCiphers != null)
      sslContextSpec.configure(ssl -> ssl.ciphers(tlsCiphers));
    else if (!http11Only)
      sslContextSpec.configure(ssl -> ssl.ciphers(Http2SecurityUtil.CIPHERS, SupportedCipherSuiteFilter.INSTANCE));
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
