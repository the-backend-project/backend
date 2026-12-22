package com.github.thxmasj.backend.http.outbox;

import io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import io.netty.resolver.DefaultAddressResolverGroup;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.List;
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
/// A client speaking HTTP/2 has a pool of connections of its own, which opens another connection to a server only
/// when those it has carry as many streams as the server allows, with as many connections to a server as
/// reactor-netty's default pool. reactor-netty's default pool, which every client shares, would open one for a request
/// rather than wait for a stream on one in use. The pool lives as long as the application, as a client is meant to: build
/// one client for all the requests rather than one for each.
public class NettyHttpClientBuilder {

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

  public NettyHttpClientBuilder tlsProtocols(List<String> tlsProtocols) {
    this.tlsProtocols = tlsProtocols;
    return this;
  }

  public NettyHttpClientBuilder tlsCiphers(List<String> tlsCiphers) {
    this.tlsCiphers = tlsCiphers;
    return this;
  }

  /// Speak HTTP/1.1 only, and offer only `http/1.1` by ALPN, e.g. to a server whose HTTP/2 misbehaves
  public NettyHttpClientBuilder http11Only() {
    this.http11Only = true;
    return this;
  }

  public HttpClient build() {
    var httpClient = (http11Only ? HttpClient.create() : HttpClient.create(http2Pool()))
        .responseTimeout(responseTimeout)
        .resolver(DefaultAddressResolverGroup.INSTANCE);
    // What the client's TLS offers by ALPN is what it speaks: offered h2 by a client which speaks HTTP/1.1 only, a
    // server may choose it and answer in HTTP/2 frames, which the client would read as HTTP/1.1
    ProtocolSslContextSpec sslContextSpec = http11Only ? Http11SslContextSpec.forClient() : Http2SslContextSpec.forClient();
    if (!http11Only)
      httpClient = httpClient.protocol(HttpProtocol.HTTP11, HttpProtocol.H2);
    // Only when given, so that a client speaking HTTP/2 keeps the ciphers its spec allows by default, those RFC 9113
    // allows HTTP/2 over
    if (tlsProtocols != null)
      sslContextSpec.configure(ssl -> ssl.protocols(tlsProtocols));
    if (tlsCiphers != null)
      sslContextSpec.configure(ssl -> ssl.ciphers(tlsCiphers));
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
    httpClient = httpClient.secure(ssl -> ssl.sslContext(sslContextSpec));
    return httpClient;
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
