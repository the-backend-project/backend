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
import java.util.regex.Pattern;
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
/// The clients speaking HTTP/2 share a pool of connections, other than reactor-netty's default pool, which opens
/// another connection to a server only when those it has carry as many streams as the server allows, with as many
/// connections to a server as reactor-netty's default pool, and closes a connection idle for a minute. reactor-netty's
/// default pool would open one for a request rather than wait for a stream on one in use.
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

  /// The TLS ciphers the client may use, by their standard names. Any HTTP/2 doesn't allow, ciphers without an ephemeral
  /// key exchange or AEAD (RFC 9113 section 9.2.2 and appendix A), take a client which speaks HTTP/1.1 only
  /// ([#http11Only()]). Not given any, a client speaking HTTP/2 offers those Netty offers for HTTP/2.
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

  /// The ciphers of TLS 1.3, all of which HTTP/2 allows
  private static final Pattern TLS13_CIPHER = Pattern.compile("TLS_(AES_128_GCM_SHA256|AES_256_GCM_SHA384|CHACHA20_POLY1305_SHA256|AES_128_CCM_SHA256|AES_128_CCM_8_SHA256)");
  /// The ciphers of TLS 1.2 HTTP/2 allows: those with an ephemeral key exchange, of DHE or ECDHE, and AEAD, of GCM, CCM
  /// or ChaCha20-Poly1305
  private static final Pattern TLS12_CIPHER = Pattern.compile("TLS_(DHE|ECDHE)_(RSA|DSS|ECDSA|PSK)_WITH_\\w+_(GCM_SHA\\d+|CCM|CCM_8|POLY1305_SHA\\d+)");

  /// Whether HTTP/2 allows the cipher, by its standard name: not on the list of those RFC 9113 prohibits (appendix A),
  /// which has every cipher without an ephemeral key exchange or AEAD (section 9.2.2)
  static boolean allowedByHttp2(String cipher) {
    return TLS13_CIPHER.matcher(cipher).matches() || TLS12_CIPHER.matcher(cipher).matches();
  }

  /// The TLS protocols and ciphers given which HTTP/2 doesn't allow
  private List<String> notAllowedByHttp2() {
    return Stream.concat(
        tlsProtocols == null ? Stream.<String>empty() : tlsProtocols.stream().filter(p -> !HTTP2_TLS_PROTOCOLS.contains(p)),
        tlsCiphers == null ? Stream.<String>empty() : tlsCiphers.stream().filter(c -> !allowedByHttp2(c))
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
    var httpClient = (http2 ? HttpClient.create(HTTP2_POOL) : HttpClient.create())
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
  ///
  /// Every client of the builder speaking HTTP/2 shares it, as clients share reactor-netty's default pool, which keeps
  /// a pool of its own for each server and settings of a client. A connection idle for a minute is closed.
  private static final ConnectionProvider HTTP2_POOL = ConnectionProvider.builder("netty-http-client")
      .allocationStrategy(Http2AllocationStrategy.builder()
          .strictConnectionReuse(true)
          .maxConnections(ConnectionProvider.DEFAULT_POOL_MAX_CONNECTIONS)
          .build())
      .maxIdleTime(Duration.ofSeconds(60))
      .evictInBackground(Duration.ofSeconds(30))
      .build();

}
