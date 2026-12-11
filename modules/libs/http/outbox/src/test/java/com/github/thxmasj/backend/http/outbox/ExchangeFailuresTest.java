package com.github.thxmasj.backend.http.outbox;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;

import com.github.thxmasj.backend.http.outbox.HttpClient.ConnectionDroppedException;
import io.netty.handler.ssl.NotSslRecordException;
import reactor.netty.internal.shaded.reactor.pool.PoolAcquirePendingLimitException;
import reactor.netty.internal.shaded.reactor.pool.PoolAcquireTimeoutException;
import java.io.EOFException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.time.Duration;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import org.junit.jupiter.api.Test;

/// The failures of an exchange are told apart by whether the request may have been sent
class ExchangeFailuresTest {

  /// Nothing is sent before the connection is made and its TLS handshake is done
  @Test
  void failureBeforeTheRequestCouldBeSentIsAConnectException() {
    var refused = new ConnectException("Connection refused");
    assertSame(refused, classified(refused));
    assertInstanceOf(ConnectException.class, classified(new UnknownHostException("unknown.invalid")));
    assertInstanceOf(ConnectException.class, classified(new NoRouteToHostException("No route to host")));
    assertInstanceOf(ConnectException.class, classified(new SSLHandshakeException("Certificate unknown")));
    // Whether or not the client tells when it starts the request, as the JDK's doesn't
    assertInstanceOf(ConnectException.class, started(new UnknownHostException("unknown.invalid")));
    assertInstanceOf(ConnectException.class, started(new NoRouteToHostException("No route to host")));
  }

  /// A failure which the client tells is before sending, also when it is wrapped
  @Test
  void failureTheClientTellsIsBeforeSendingIsAConnectException() {
    var clients = new IllegalStateException("No connection");
    assertInstanceOf(ConnectException.class, ExchangeFailures.classified(clients, t -> t == clients, false));
    assertInstanceOf(
        ConnectException.class,
        ExchangeFailures.classified(new RuntimeException(clients), t -> t == clients, false)
    );
    assertSame(clients, classified(clients));
  }

  /// A TLS client to a peer which doesn't speak TLS, and no connection had from reactor-netty's pool, are failures of
  /// Netty before which nothing is sent. The timeout of acquiring a connection is not one of the exchange, after which
  /// the request may have been sent.
  @Test
  void failureOfNettyBeforeTheRequestCouldBeSentIsAConnectException() {
    var notTls = new NotSslRecordException("not an SSL/TLS record");
    assertInstanceOf(ConnectException.class, NettyHttpClient.classified(notTls, false));
    assertInstanceOf(ConnectException.class, NettyHttpClient.classified(new RuntimeException(notTls), false));
    var acquireTimeout = new PoolAcquireTimeoutException(Duration.ofSeconds(45));
    assertInstanceOf(ConnectException.class, NettyHttpClient.classified(acquireTimeout, false));
    var pendingLimit = new PoolAcquirePendingLimitException(10);
    assertInstanceOf(ConnectException.class, NettyHttpClient.classified(pendingLimit, false));
  }

  /// Netty wraps some of the failures before the request could be sent
  @Test
  void wrappedFailureBeforeTheRequestCouldBeSentIsAConnectException() {
    // As in Netty's DecoderException, which is a RuntimeException
    assertInstanceOf(ConnectException.class, classified(new RuntimeException(new SSLHandshakeException("Certificate unknown"))));
    assertInstanceOf(ConnectException.class, classified(new IOException(new UnknownHostException("unknown.invalid"))));
  }

  /// A handshake after the request was started, e.g. of TLS 1.3 post-handshake client authentication, which a server
  /// may ask for once it has the request, comes after the request may have been handled
  @Test
  void failedHandshakeAfterTheRequestWasStartedIsADroppedConnection() {
    var handshake = new SSLHandshakeException("Certificate required");
    assertInstanceOf(ConnectionDroppedException.class, ExchangeFailures.classified(handshake, _ -> false, true));
    assertInstanceOf(
        ConnectionDroppedException.class,
        ExchangeFailures.classified(new IOException(handshake), _ -> false, true)
    );
    assertInstanceOf(ConnectionDroppedException.class, NettyHttpClient.classified(handshake, true));
  }

  /// Before the client started the request, nothing was sent, whatever the I/O failure, e.g. of the NIO transport when
  /// the network can't be reached
  @Test
  void ioFailureBeforeTheRequestWasStartedIsAConnectException() {
    assertInstanceOf(ConnectException.class, classified(new SocketException("Network is unreachable")));
    assertInstanceOf(ConnectException.class, classified(new SocketException("Connection reset")));
    assertInstanceOf(ConnectException.class, classified(new SSLException("Closed")));
  }

  @Test
  void otherIoFailureOnceTheRequestWasStartedIsADroppedConnection() {
    assertInstanceOf(ConnectionDroppedException.class, started(new SocketException("Connection reset")));
    assertInstanceOf(ConnectionDroppedException.class, started(new EOFException()));
    assertInstanceOf(ConnectionDroppedException.class, started(new SSLException("Closed")));
    assertInstanceOf(ConnectionDroppedException.class, started(new IOException("Premature close")));
  }

  @Test
  void otherFailureIsAsItIs() {
    var failure = new IllegalStateException();
    assertSame(failure, classified(failure));
    assertSame(failure, started(failure));
  }


  /// As for a client without failures of its own before sending, which hadn't started the request
  private static Throwable classified(Throwable failure) {
    return ExchangeFailures.classified(failure, _ -> false, false);
  }

  /// As for a client without failures of its own before sending, which may have started the request
  private static Throwable started(Throwable failure) {
    return ExchangeFailures.classified(failure, _ -> false, true);
  }

}
