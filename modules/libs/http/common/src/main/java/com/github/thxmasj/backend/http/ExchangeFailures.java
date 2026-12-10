package com.github.thxmasj.backend.http;

import com.github.thxmasj.backend.http.HttpClient.ConnectionDroppedException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import java.util.function.Predicate;
import javax.net.ssl.SSLHandshakeException;

/// Tells the I/O failures of an exchange apart by whether the request may have been sent, the same way for every
/// [HttpClient], after the timeouts are told apart, whose exceptions are I/O failures too in some clients
final class ExchangeFailures {

  private ExchangeFailures() {}

  /// A [ConnectException] for a failure before the request could be sent: the connection couldn't be made, as the host
  /// is unknown or can't be reached, or the TLS handshake failed before the request was started, or the failure is one
  /// the client tells is before sending, e.g. one of Netty. The failure may be the cause of another one, as Netty wraps
  /// some of them, e.g. in a `DecoderException`. A [ConnectionDroppedException] for another I/O failure, after the
  /// connection was made, e.g. reactor-netty's `PrematureCloseException` or a connection reset by the peer. So is an
  /// `SSLException` which isn't one of the handshake, as it may come after the request was sent: the request is then
  /// taken to be one which may have been handled, the safe side for an outbox which sends it at most once. So is a
  /// failed handshake after the request was started, e.g. of TLS 1.3 post-handshake client authentication, which a
  /// server may ask for once it has the request, or of a renegotiation. Any other failure as it is.
  ///
  /// @param clientsBeforeSending whether a failure of the client, or one of its causes, is one before which nothing is
  ///                             sent, e.g. one of Netty
  /// @param requestStarted       whether the client may have started writing the request
  static Throwable classified(Throwable failure, Predicate<Throwable> clientsBeforeSending, boolean requestStarted) {
    if (failure instanceof ConnectException)
      return failure;
    if (beforeSending(failure, clientsBeforeSending, requestStarted))
      return new ConnectException(failure.toString()).initCause(failure);
    if (failure instanceof IOException)
      return new ConnectionDroppedException(failure);
    return failure;
  }

  /// Whether the failure, or one of its causes, is one before which nothing is sent
  private static boolean beforeSending(
      Throwable failure,
      Predicate<Throwable> clientsBeforeSending,
      boolean requestStarted
  ) {
    Throwable t = failure;
    // A cyclic chain of causes is walked only so far
    for (int depth = 0; t != null && depth < 100; t = t.getCause(), depth++)
      if (t instanceof ConnectException
          || t instanceof UnknownHostException
          || t instanceof NoRouteToHostException
          || t instanceof SSLHandshakeException && !requestStarted
          || clientsBeforeSending.test(t))
        return true;
    return false;
  }

}
