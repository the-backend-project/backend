package com.github.thxmasj.backend.http.inbox;

import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpResponse;
import java.time.Duration;
import java.util.function.Function;
import reactor.core.publisher.Mono;

/// Receives HTTP requests and feeds them to the HTTP inbox of a state machine. The response is taken from the response
/// event produced by the inbox' request routing.
///
/// A request is answered with 504 Gateway Timeout if its response timeout passes first, counted from when it is
/// received, the reading of its body and the filters included, and with 500 Internal Server Error if it fails or a
/// filter gives no response.
///
/// Filters can be added to e.g. authenticate, log, rewrite or short-circuit requests before they reach the inbox.
///
/// [NettyHttpServer] is the implementation with reactor-netty.
public interface HttpServer {

  /// Intercepts a request on its way to the inbox. A filter can pass the request, possibly modified, on to `next`, or
  /// respond by itself without calling `next`.
  @FunctionalInterface
  interface Filter {

    Mono<HttpResponse<byte[]>> filter(HttpRequest<byte[]> request, Function<HttpRequest<byte[]>, Mono<HttpResponse<byte[]>>> next);

  }

  /// A server listening on a port, until it is closed
  interface Listening extends AutoCloseable {

    /// The port the server listens on, e.g. the ephemeral one it was given for port 0
    int port();

    /// Stops listening, and waits up to the given time for the server to stop. It returns when the time has passed,
    /// also if the server hasn't stopped by then, e.g. as a request is still being answered.
    ///
    /// @throws IllegalStateException if called on a thread which mustn't block, e.g. one answering requests
    void close(Duration timeout);

    /// Waits until the server is closed, e.g. by a shutdown hook: once [#close(Duration)] has returned, so the requests
    /// being answered have finished or been cut off, and e.g. the state machine can be closed after it
    void awaitClosed();

    /// Stops listening, and waits up to 10 seconds for the server to stop
    @Override
    default void close() {
      close(Duration.ofSeconds(10));
    }

  }

  /// Returns a server which also applies the given filter. Filters are applied in the order they are added, so the
  /// first filter added sees the request first.
  HttpServer filter(Filter filter);

  /// Starts listening on the given port. Use port 0 to bind to an ephemeral port.
  Listening listen(int port);

}
