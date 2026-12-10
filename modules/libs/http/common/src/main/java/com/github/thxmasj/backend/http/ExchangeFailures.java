package com.github.thxmasj.backend.http;

import com.github.thxmasj.backend.http.HttpClient.ConnectionDroppedException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import io.netty.handler.ssl.NotSslRecordException;
import reactor.netty.internal.shaded.reactor.pool.PoolAcquirePendingLimitException;
import reactor.netty.internal.shaded.reactor.pool.PoolAcquireTimeoutException;
import javax.net.ssl.SSLHandshakeException;

/// Tells the I/O failures of an exchange apart by whether the request may have been sent, the same way for every
/// [HttpClient], after the timeouts are told apart, whose exceptions are I/O failures too in some clients
final class ExchangeFailures {

  private ExchangeFailures() {}

  /// A [ConnectException] for a failure before the request could be sent: the connection couldn't be made, as the
  /// host is unknown or can't be reached, or the TLS handshake failed, before which nothing is sent, e.g. as the peer
  /// doesn't speak TLS (Netty's [NotSslRecordException]), or no connection could be had from reactor-netty's pool, as
  /// none was free in time or too many requests waited for one. The failure may be the cause of another one, as Netty wraps
  /// some of them, e.g. in a `DecoderException`. A [ConnectionDroppedException] for another I/O failure, after the
  /// connection was made, e.g. reactor-netty's `PrematureCloseException` or a connection reset by the peer. So is an
  /// `SSLException` which isn't one of the handshake, as it may come after the request was sent: the request is then
  /// taken to be one which may have been handled, the safe side for an outbox which sends it at most once. Any other
  /// failure as it is.
  static Throwable classified(Throwable failure) {
    if (failure instanceof ConnectException)
      return failure;
    if (beforeSending(failure))
      return new ConnectException(failure.toString()).initCause(failure);
    if (failure instanceof IOException)
      return new ConnectionDroppedException(failure);
    return failure;
  }

  /// Whether the failure, or one of its causes, is one before which nothing is sent
  private static boolean beforeSending(Throwable failure) {
    Throwable t = failure;
    // A cyclic chain of causes is walked only so far
    for (int depth = 0; t != null && depth < 100; t = t.getCause(), depth++)
      if (t instanceof ConnectException
          || t instanceof UnknownHostException
          || t instanceof NoRouteToHostException
          || t instanceof SSLHandshakeException
          || t instanceof NotSslRecordException
          || t instanceof PoolAcquireTimeoutException
          || t instanceof PoolAcquirePendingLimitException)
        return true;
    return false;
  }

}
