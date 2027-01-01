package com.github.thxmasj.backend.http.outbox;

import io.netty.handler.codec.http2.Http2SecurityUtil;
import io.netty.handler.ssl.SupportedCipherSuiteFilter;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import io.netty.util.AttributeKey;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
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
/// The clients speaking HTTP/2 share a pool of connections, other than reactor-netty's default pool, which keeps the
/// connections of each server and client apart, opens another connection to a server only when those it has carry as
/// many streams as the server allows, with as many connections to a server and client as reactor-netty's default
/// pool. reactor-netty's default pool would open one for a request rather than wait for a stream on one in use. The
/// clients speaking HTTP/1.1 only share another pool, with as many connections to a server as reactor-netty's default
/// pool. Both pools close a connection idle for a minute, and let go of what they keep for a server, e.g. one named by
/// whoever sends the requests, once it has had no connections for five minutes, which reactor-netty's default pool
/// keeps for as long as the process runs.
///
/// A request waits for a connection, or a stream of HTTP/2, to its server for at most 45 seconds, as in
/// reactor-netty's default pool. A client speaking HTTP/1.1 only has at most twice as many requests waiting for a
/// server as there may be connections to it, and fails a request beyond that at once, as reactor-netty's default pool
/// does. reactor-netty's pool of HTTP/2 doesn't limit the requests waiting, and neither does the builder for the
/// requests a client speaking HTTP/2 sends in HTTP/1.1 to a server requiring it, so those wait only as long as a
/// request may wait for a connection. The limits hold for the connections of each client built, as reactor-netty keeps
/// those of each client and server apart, so a client that is to limit the connections to a server is built once.
/// Given other limits, see
/// [#maxConnections(int)], [#maxWaitingRequests(int)] and [#maxWaitForConnection(Duration)], the client shares a pool
/// with the clients given the same limits, with those limits and otherwise like the pool it would share without them.
/// The builder keeps a pool for each set of limits it has been given for as long as the process runs, so give it a few
/// fixed sets of limits, not ones computed for each request.
///
/// A client speaking HTTP/2 carries the TLS of HTTP/1.1 only, with the same settings, which a [NettyHttpClient] sends
/// the requests to a server with, with the rest of the client as it was given, once the server has told that it requires
/// HTTP/1.1 (see [NettyHttpClient]).
///
/// The client resolves host names with reactor-netty's default resolver, Netty's asynchronous DNS resolver, with the
/// name servers and search domains of the system (`/etc/resolv.conf`) and the hosts file, so that a lookup waiting for a
/// slow name server, or one that never answers, holds up only the request whose host it is, not the other connections
/// on the same event loop, as the JDK's blocking resolver would.
///
/// Given [#maxResponseBodySize(int)], the client takes a response body of at most that many bytes, e.g. of a server it
/// doesn't trust, so that it doesn't read a body of any size into memory.
public class NettyHttpClientBuilder {

  /// The TLS of HTTP/1.1 only a client speaking HTTP/2 carries, as an attribute of reactor-netty's client
  static final AttributeKey<ProtocolSslContextSpec> HTTP11_TLS = AttributeKey.valueOf(NettyHttpClientBuilder.class, "http11Tls");
  /// The most bytes of a response body the client takes, as an attribute of reactor-netty's client
  static final AttributeKey<Integer> MAX_RESPONSE_BODY_SIZE =
      AttributeKey.valueOf(NettyHttpClientBuilder.class, "maxResponseBodySize");

  private Duration responseTimeout;
  private boolean trustServerCertificate;
  private List<X509Certificate> serverTrustCertificates;
  private String clientCertificate;
  private String clientKey;
  private List<String> tlsProtocols;
  private List<String> tlsCiphers;
  private boolean http11Only;
  private Integer maxResponseBodySize;
  private Integer maxConnections;
  private Integer maxWaitingRequests;
  private Duration maxWaitForConnection;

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

  /// The TLS ciphers the client may use. Any HTTP/2 doesn't allow, those RFC 9113 lists in appendix A, ciphers without
  /// an ephemeral key exchange or AEAD (section 9.2.2), take a client which speaks HTTP/1.1 only ([#http11Only()]), as
  /// do ciphers given by other names than their standard ones, or Java's, e.g. by OpenSSL's, which can't be checked. Not given any, a client speaking HTTP/2 offers those Netty offers for HTTP/2.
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

  /// The most bytes of a response body the client takes. A [NettyHttpClient] fails the exchange of a response whose
  /// `Content-Length` is larger at once, and one whose body grows larger as soon as more bytes than that have come,
  /// without reading the rest, with a [HttpClient.ResponseTooLargeException]: over HTTP/1.1 it closes the connection,
  /// and over HTTP/2 it resets the stream, so that the other requests on the connection go on. Not given, a body of any
  /// size is taken.
  ///
  /// @throws IllegalArgumentException if `bytes` is negative
  public NettyHttpClientBuilder maxResponseBodySize(int bytes) {
    if (bytes < 0)
      throw new IllegalArgumentException("The most bytes of a response body can't be negative: " + bytes);
    this.maxResponseBodySize = bytes;
    return this;
  }

  /// The most connections the client opens to a server, e.g. to keep the load on a server down, or to carry more
  /// requests at a time than the default, twice the number of processors and at least 16. Other clients built with
  /// the same limit open as many connections of their own. Given, the client shares a pool with those given the same
  /// limits.
  ///
  /// @throws IllegalArgumentException if `connections` isn't positive
  public NettyHttpClientBuilder maxConnections(int connections) {
    if (connections <= 0)
      throw new IllegalArgumentException("The most connections to a server must be positive: " + connections);
    this.maxConnections = connections;
    return this;
  }

  /// The most requests which wait for a connection to a server, when all those the client may have are in use, of a
  /// client speaking HTTP/1.1 only ([#http11Only()]), as reactor-netty's pool of HTTP/2 doesn't limit them. A request
  /// beyond that fails at once, as one not sent, with a [java.net.ConnectException], and with 0 a request doesn't wait
  /// at all. Not given, twice the most connections to a server. Given, the client shares a pool with those given the
  /// same limits.
  ///
  /// @throws IllegalArgumentException if `requests` is negative
  public NettyHttpClientBuilder maxWaitingRequests(int requests) {
    if (requests < 0)
      throw new IllegalArgumentException("The most requests waiting for a connection can't be negative: " + requests);
    this.maxWaitingRequests = requests;
    return this;
  }

  /// How long a request waits for a connection, or a stream of HTTP/2, to its server, when all those the client may
  /// have are in use, e.g. up to the longest deadline of the requests rather than the default 45 seconds: a fixed wait,
  /// not one computed for each request, as the clients given the same limits share a pool, which the builder keeps for
  /// as long as the process runs. It is counted in milliseconds, as reactor-netty's pool counts it. A request still
  /// waiting then fails, as one not sent, with a [java.net.ConnectException]. Given, the client shares a pool with
  /// those given the same limits. A request of a client speaking HTTP/1.1 only which shouldn't wait at all takes
  /// [#maxWaitingRequests(int)] of 0 instead.
  ///
  /// @throws IllegalArgumentException if `timeout` is shorter than a millisecond, which reactor-netty's pool counts the
  ///                                  wait in and, as zero, waits without end for
  public NettyHttpClientBuilder maxWaitForConnection(Duration timeout) {
    if (timeout.toMillis() < 1)
      throw new IllegalArgumentException("The wait for a connection must be at least a millisecond: " + timeout);
    this.maxWaitForConnection = timeout;
    return this;
  }

  /// The TLS protocols HTTP/2 allows (RFC 9113 section 9.2)
  private static final Set<String> HTTP2_TLS_PROTOCOLS = Set.of("TLSv1.2", "TLSv1.3");

  /// Whether HTTP/2 allows the cipher, given by its standard name, e.g. `TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256`, or the
  /// name Java gives it, starting with `SSL_` instead: whether it isn't on the list of those RFC 9113 prohibits
  /// (appendix A). A cipher given by another name, e.g. OpenSSL's, isn't allowed, as it can't be told whether it is on
  /// the list: Netty's conversion of OpenSSL's names gives names of its own to some, e.g. those of CCM.
  static boolean allowedByHttp2(String cipher) {
    String standard;
    if (cipher.startsWith("TLS_"))
      standard = cipher;
    else if (cipher.startsWith("SSL_"))
      standard = "TLS_" + cipher.substring("SSL_".length());
    else
      return false;
    return !ProhibitedCiphers.NAMES.contains(standard);
  }

  /// The TLS protocols and ciphers given which HTTP/2 doesn't allow
  private List<String> notAllowedByHttp2() {
    return Stream.concat(
        tlsProtocols == null ? Stream.<String>empty() : tlsProtocols.stream().filter(p -> !HTTP2_TLS_PROTOCOLS.contains(p)),
        tlsCiphers == null ? Stream.<String>empty() : tlsCiphers.stream().filter(c -> !allowedByHttp2(c))
    ).toList();
  }

  /// @throws IllegalArgumentException if the client is given TLS protocols or ciphers HTTP/2 doesn't allow, or the most
  ///                                  requests waiting for a connection, but isn't to speak HTTP/1.1 only
  public HttpClient build() {
    boolean http2 = !http11Only;
    if (http2 && maxWaitingRequests != null)
      throw new IllegalArgumentException("The most requests waiting for a connection, " + maxWaitingRequests
          + ", which reactor-netty's pool of HTTP/2 doesn't limit, only a client speaking HTTP/1.1 only takes: build it "
          + "with http11Only(), or leave it out");
    var notAllowed = http2 ? notAllowedByHttp2() : List.<String>of();
    if (!notAllowed.isEmpty())
      throw new IllegalArgumentException("TLS protocols or ciphers HTTP/2 doesn't allow, or ciphers not given by their "
          + "standard names, " + notAllowed + ", which only a client speaking HTTP/1.1 only offers: build it with "
          + "http11Only(), or leave them out or name them by their standard names");
    var httpClient = client(http2).responseTimeout(responseTimeout);
    if (maxResponseBodySize != null)
      httpClient = httpClient.attr(MAX_RESPONSE_BODY_SIZE, maxResponseBodySize);
    var sslContextSpec = sslContextSpec(http2);
    if (http2)
      httpClient = httpClient.attr(HTTP11_TLS, sslContextSpec(false));
    return httpClient.secure(ssl -> ssl.sslContext(sslContextSpec));
  }

  /// The client to build on, sharing the pool of the clients given the same limits, the defaults if none were given
  private HttpClient client(boolean http2) {
    var connections = maxConnections != null ? maxConnections : ConnectionProvider.DEFAULT_POOL_MAX_CONNECTIONS;
    var limits = new Limits(
        http2,
        connections,
        http2 ? -1 : maxWaitingRequests != null ? maxWaitingRequests : (int) Math.min(2L * connections, Integer.MAX_VALUE),
        Duration.ofMillis(maxWaitForConnection != null ? maxWaitForConnection.toMillis() : ConnectionProvider.DEFAULT_POOL_ACQUIRE_TIMEOUT)
    );
    return CLIENTS.computeIfAbsent(limits, Limits::client);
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

  /// How long a connection may be idle before the pool closes it
  private static final Duration MAX_IDLE_TIME = Duration.ofSeconds(60);
  /// How long a server may have had no connections before the pool lets go of what it keeps for it
  private static final Duration MAX_INACTIVE_TIME = Duration.ofMinutes(5);

  /// A pool of at most `maxConnections` connections to a server, with at most `maxWaitingRequests` requests waiting
  /// for one, or any number with `-1`, each for at most `maxWait`, which closes a connection idle for `maxIdleTime` and lets go of what it keeps
  /// for a server without connections for `maxInactiveTime`, e.g. of a server no longer sent requests, checking for
  /// both every half of `maxIdleTime`.
  ///
  /// A pool for HTTP/2 reuses the connections it has as long as they carry fewer streams than their servers allow,
  /// which its allocation strategy limits instead of the pool's `maxConnections`. It keeps a pool of its own for each
  /// server and client, as each client has TLS of its own. Its clients speaking HTTP/2 get no limit of the requests
  /// waiting from reactor-netty, but those falling back to HTTP/1.1 (see [NettyHttpClient]) get the connections of the
  /// pool itself, with its `maxWaitingRequests`, which is therefore `-1` for the clients of the builder, so that they
  /// don't limit the requests waiting either.
  static ConnectionProvider pool(
      boolean http2,
      int maxConnections,
      int maxWaitingRequests,
      Duration maxWait,
      Duration maxIdleTime,
      Duration maxInactiveTime
  ) {
    var checkEvery = maxIdleTime.dividedBy(2);
    var builder = ConnectionProvider.builder(http2 ? "netty-http-client" : "netty-http-client-http11")
        .maxConnections(maxConnections)
        .pendingAcquireMaxCount(maxWaitingRequests)
        .pendingAcquireTimeout(maxWait)
        .maxIdleTime(maxIdleTime)
        .evictInBackground(checkEvery)
        .disposeInactivePoolsInBackground(checkEvery, maxInactiveTime);
    if (http2)
      builder.allocationStrategy(Http2AllocationStrategy.builder()
          .strictConnectionReuse(true)
          .maxConnections(maxConnections)
          .build());
    return builder.build();
  }

  /// The limits of a pool, and whether its clients speak HTTP/2
  private record Limits(boolean http2, int maxConnections, int maxWaitingRequests, Duration maxWait) {

    /// A client with a pool of its own with these limits. One speaking HTTP/2 is made with reactor-netty's
    /// `HttpClient.create(ConnectionProvider)`, which keeps pools of HTTP/2 of its own, so that the clients made from it
    /// share them.
    HttpClient client() {
      var pool = pool(http2, maxConnections, maxWaitingRequests, maxWait, MAX_IDLE_TIME, MAX_INACTIVE_TIME);
      return http2 ? HttpClient.create(pool).protocol(HttpProtocol.HTTP11, HttpProtocol.H2) : HttpClient.create(pool);
    }

  }

  /// The client every client of the builder is made from, one for each set of limits, so that the clients given the
  /// same limits share a pool, and a client built for each request doesn't leave a pool behind
  private static final Map<Limits, HttpClient> CLIENTS = new ConcurrentHashMap<>();

}
