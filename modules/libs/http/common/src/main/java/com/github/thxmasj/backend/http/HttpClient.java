package com.github.thxmasj.backend.http;

import reactor.core.publisher.Mono;
import java.time.Duration;
import java.util.Set;

public interface HttpClient {

  Mono<HttpResponse<byte[]>> exchange(HttpRequest<byte[]> message);

  /// The names of the headers the client adds to every request itself, e.g. `Authorization` with its access token,
  /// which a request message must not have, as it would be sent with both. An outbox fails the transition dispatching
  /// a request message with one of them, before the request is stored or sent.
  default Set<String> fixedHeaders() {
    return Set.of();
  }

  /// The connection broke after it was made, e.g. as the peer closed it before the whole response came, so the request
  /// may have been sent and handled. A connection which couldn't be made is a `java.net.ConnectException` instead.
  class ConnectionDroppedException extends RuntimeException {

    public ConnectionDroppedException(Throwable cause) {
      super("Connection dropped: " + cause, cause);
    }

    /// Whether the failure of an exchange is a connection broken after it was made: an I/O failure which isn't one to
    /// connect, after the timeouts are told apart, whose exceptions are I/O failures too in some clients
    static boolean isDropped(Throwable failure) {
      return failure instanceof java.io.IOException && !(failure instanceof java.net.ConnectException);
    }

  }

  class TimeoutException extends RuntimeException {

    public TimeoutException(Duration elapsedTime, Throwable cause) {
      super(String.format("Client timeout after %s", elapsedTime), cause);
    }

  }
}
