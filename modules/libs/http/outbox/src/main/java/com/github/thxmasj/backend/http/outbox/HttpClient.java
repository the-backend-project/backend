package com.github.thxmasj.backend.http.outbox;

import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpResponse;
import reactor.core.publisher.Mono;
import java.time.Duration;
import java.util.Set;

public interface HttpClient {

  /// Sends the request and gives its response
  ///
  /// @param maxWait how long the client may wait for what the request needs before it is sent, e.g. an access token,
  ///                which a client waiting for nothing ignores
  Mono<HttpResponse<byte[]>> exchange(HttpRequest<byte[]> message, Duration maxWait);

  /// The names of the headers the client adds to every request itself, e.g. `Authorization` with its access token,
  /// which a request message must not have, as it would be sent with both. An outbox fails the transition dispatching
  /// a request message with one of them, before the request is stored or sent.
  default Set<String> fixedHeaders() {
    return Set.of();
  }

  /// No access token could be had for the request, e.g. as the token endpoint is unavailable or refuses the client's
  /// credentials, so it wasn't sent
  class NoAccessTokenException extends RuntimeException {

    public NoAccessTokenException(Throwable cause) {
      super("No access token: " + cause, cause);
    }

  }

  /// The connection broke after it was made, e.g. as the peer closed it before the whole response came, so the request
  /// may have been sent and handled. A connection which couldn't be made is a `java.net.ConnectException` instead.
  class ConnectionDroppedException extends RuntimeException {

    public ConnectionDroppedException(Throwable cause) {
      super("Connection dropped: " + cause, cause);
    }

  }

  /// The response body is larger than the client takes, e.g. one of [NettyHttpClientBuilder#maxResponseBodySize(int)],
  /// so the rest of it wasn't read. The server had the request and answered it.
  class ResponseTooLargeException extends RuntimeException {

    public ResponseTooLargeException(int maxSize) {
      super("The response body is larger than the client takes, " + maxSize + " bytes");
    }

  }

  class TimeoutException extends RuntimeException {

    public TimeoutException(Duration elapsedTime, Throwable cause) {
      super(String.format("Client timeout after %s", elapsedTime), cause);
    }

  }
}
