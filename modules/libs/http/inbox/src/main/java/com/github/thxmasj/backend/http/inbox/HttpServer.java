package com.github.thxmasj.backend.http.inbox;

import java.time.Duration;

/// Receives HTTP requests and feeds them to the HTTP inbox of a state machine. The response is taken from the response
/// event produced by the inbox' request routing.
///
/// A request is answered with 504 Gateway Timeout if its response timeout passes first, counted from when it is
/// received, the reading of its body included, and with 500 Internal Server Error if it fails. Every request goes to
/// the inbox, so what the application answers, e.g. a health check or a static file, is an inbox request, one which
/// isn't stored if it needs no database.
///
/// [NettyHttpServer] is the implementation with reactor-netty.
public interface HttpServer {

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

  /// Starts listening on the given port. Use port 0 to bind to an ephemeral port.
  Listening listen(int port);

}
