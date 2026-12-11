package com.github.thxmasj.backend.http.outbox;

import com.github.thxmasj.backend.http.outbox.HttpClient.ConnectionDroppedException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import java.util.function.Predicate;

/// Tells the I/O failures of an exchange apart by whether the request may have been sent, the same way for every
/// [HttpClient], after the timeouts are told apart, whose exceptions are I/O failures too in some clients
final class ExchangeFailures {

  private ExchangeFailures() {}

  /// A [ConnectException] for a failure before the request could be sent: the connection couldn't be made, as the host
  /// is unknown or can't be reached, any I/O failure before the client started the request, e.g. of the TLS handshake
  /// or as the network can't be reached, or a failure the client tells is before sending, e.g. one of Netty. The
  /// failure may be the cause of another one, as Netty wraps some of them, e.g. in a `DecoderException`.
  ///
  /// A [ConnectionDroppedException] for any other I/O failure, once the request may have been started, e.g.
  /// reactor-netty's `PrematureCloseException`, a connection reset by the peer, or a failed TLS handshake, e.g. of TLS
  /// 1.3 post-handshake client authentication, which a server may ask for once it has the request, or of a
  /// renegotiation: the request is then taken to be one which may have been handled, the safe side for an outbox which
  /// sends it at most once. A client which can't tell whether it started the request, as the JDK's, takes it to have.
  /// Any other failure as it is.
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
          || t instanceof IOException && !requestStarted
          || clientsBeforeSending.test(t))
        return true;
    return false;
  }

}
