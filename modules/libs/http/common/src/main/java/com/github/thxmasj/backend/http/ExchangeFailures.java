package com.github.thxmasj.backend.http;

import com.github.thxmasj.backend.http.HttpClient.ConnectionDroppedException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import javax.net.ssl.SSLHandshakeException;

/// Tells the I/O failures of an exchange apart by whether the request may have been sent, the same way for every
/// [HttpClient], after the timeouts are told apart, whose exceptions are I/O failures too in some clients
final class ExchangeFailures {

  private ExchangeFailures() {}

  /// A [ConnectException] for a failure before the request could be sent: the connection couldn't be made, as the
  /// host is unknown or can't be reached, or the TLS handshake failed, before which nothing is sent. A
  /// [ConnectionDroppedException] for another I/O failure, after the connection was made, e.g. reactor-netty's
  /// `PrematureCloseException` or a connection reset by the peer. Any other failure as it is.
  static Throwable classified(Throwable failure) {
    if (failure instanceof ConnectException)
      return failure;
    if (failure instanceof UnknownHostException || failure instanceof NoRouteToHostException || failure instanceof SSLHandshakeException)
      return new ConnectException(failure.toString()).initCause(failure);
    if (failure instanceof IOException)
      return new ConnectionDroppedException(failure);
    return failure;
  }

}
