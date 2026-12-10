package com.github.thxmasj.backend.http;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;

import com.github.thxmasj.backend.http.HttpClient.ConnectionDroppedException;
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
    assertSame(refused, ExchangeFailures.classified(refused));
    assertInstanceOf(ConnectException.class, ExchangeFailures.classified(new UnknownHostException("unknown.invalid")));
    assertInstanceOf(ConnectException.class, ExchangeFailures.classified(new NoRouteToHostException("No route to host")));
    assertInstanceOf(ConnectException.class, ExchangeFailures.classified(new SSLHandshakeException("Certificate unknown")));
    // A TLS client to a peer which doesn't speak TLS
    assertInstanceOf(ConnectException.class, ExchangeFailures.classified(new NotSslRecordException("not an SSL/TLS record")));
  }

  /// No connection could be had from the pool, so nothing was sent. The timeout of acquiring one is not one of the
  /// exchange, which may have been sent.
  @Test
  void failureToAcquireAPooledConnectionIsAConnectException() {
    assertInstanceOf(ConnectException.class, ExchangeFailures.classified(new PoolAcquireTimeoutException(Duration.ofSeconds(45))));
    assertInstanceOf(ConnectException.class, ExchangeFailures.classified(new PoolAcquirePendingLimitException(10)));
  }

  /// Netty wraps some of the failures before the request could be sent
  @Test
  void wrappedFailureBeforeTheRequestCouldBeSentIsAConnectException() {
    // As in Netty's DecoderException, which is a RuntimeException
    assertInstanceOf(ConnectException.class, ExchangeFailures.classified(new RuntimeException(new SSLHandshakeException("Certificate unknown"))));
    assertInstanceOf(ConnectException.class, ExchangeFailures.classified(new IOException(new UnknownHostException("unknown.invalid"))));
  }

  @Test
  void otherIoFailureIsADroppedConnection() {
    assertInstanceOf(ConnectionDroppedException.class, ExchangeFailures.classified(new SocketException("Connection reset")));
    assertInstanceOf(ConnectionDroppedException.class, ExchangeFailures.classified(new EOFException()));
    assertInstanceOf(ConnectionDroppedException.class, ExchangeFailures.classified(new SSLException("Closed")));
    assertInstanceOf(ConnectionDroppedException.class, ExchangeFailures.classified(new IOException("Premature close")));
  }

  @Test
  void otherFailureIsAsItIs() {
    var failure = new IllegalStateException();
    assertSame(failure, ExchangeFailures.classified(failure));
  }

}
