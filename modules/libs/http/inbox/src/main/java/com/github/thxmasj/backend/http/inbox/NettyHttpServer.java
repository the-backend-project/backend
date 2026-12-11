package com.github.thxmasj.backend.http.inbox;

import com.github.thxmasj.backend.core.StateMachine;
import com.github.thxmasj.backend.http.Headers;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpRequest.Method;
import com.github.thxmasj.backend.http.HttpResponse;
import io.netty.buffer.Unpooled;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.util.concurrent.GlobalEventExecutor;
import java.net.URI;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.UnaryOperator;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.netty.Connection;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServerRequest;
import reactor.netty.http.server.HttpServerResponse;

/// An [HttpServer] with reactor-netty
///
/// It shuts down gracefully: closing it stops accepting connections, closes the idle ones, and lets the requests being
/// answered finish within the time given to [Listening#close(Duration)], after which their connections are closed.
public final class NettyHttpServer implements HttpServer {

  private final InboxExchange exchange;
  private final UnaryOperator<reactor.netty.http.server.HttpServer> options;

  /// A server with a response timeout of 30 seconds
  ///
  /// @param stateMachine the state machine created with the entity types of the inbox, see [HttpInbox#entityTypes()]
  /// @throws IllegalArgumentException if the state machine doesn't run the request routing of the inbox
  public NettyHttpServer(StateMachine stateMachine, HttpInbox inbox) {
    this(stateMachine, inbox, Duration.ofSeconds(30));
  }

  /// @param responseTimeout how long a request may take before it is answered with 504 Gateway Timeout, counted from
  ///                        when it is received, the reading of its body and the filters included. One longer than a
  ///                        hundred years is taken as a hundred years.
  /// @throws NullPointerException if the response timeout is null
  /// @throws IllegalArgumentException if the response timeout is negative, or the state machine doesn't run the
  ///                                  request routing of the inbox
  public NettyHttpServer(StateMachine stateMachine, HttpInbox inbox, Duration responseTimeout) {
    this(new InboxExchange(stateMachine, inbox, responseTimeout), UnaryOperator.identity());
  }

  private NettyHttpServer(InboxExchange exchange, UnaryOperator<reactor.netty.http.server.HttpServer> options) {
    this.exchange = exchange;
    this.options = options;
  }

  @Override
  public NettyHttpServer filter(Filter filter) {
    return new NettyHttpServer(exchange.filter(filter), options);
  }

  /// Returns a server which also configures the reactor-netty server with the given options, e.g. host, TLS and
  /// protocols. The port is the one given to [#listen(int)], and the channel group is the server's own, which it shuts
  /// down gracefully with.
  public NettyHttpServer options(UnaryOperator<reactor.netty.http.server.HttpServer> options) {
    Objects.requireNonNull(options, "options");
    UnaryOperator<reactor.netty.http.server.HttpServer> previous = this.options;
    return new NettyHttpServer(exchange, server -> options.apply(previous.apply(server)));
  }

  @Override
  public Listening listen(int port) {
    // The connections of this server, which reactor-netty lets finish the requests being answered when the server is
    // disposed
    ChannelGroup connections = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE);
    DisposableServer server = options.apply(reactor.netty.http.server.HttpServer.create())
        .port(port)
        .channelGroup(connections)
        .handle(this::handle)
        .bindNow();
    // Completed once close has returned, the requests being answered then finished or cut off
    CompletableFuture<Void> closed = new CompletableFuture<>();
    return new Listening() {
      @Override
      public int port() {
        return server.port();
      }

      @Override
      public void close(Duration timeout) {
        // Waiting would block e.g. the event loop answering the requests waited for, and fail
        if (Schedulers.isInNonBlockingThread())
          throw new IllegalStateException(
              "The server can't be closed on a thread which mustn't block, such as " + Thread.currentThread().getName()
          );
        try {
          server.disposeNow(timeout);
        } catch (IllegalStateException e) {
          // A request is still being answered when the timeout passes, the only failure of disposing on a thread which
          // may block. The server doesn't accept connections any more, and the connections left are closed, rather
          // than kept open for as long as their requests take.
          connections.close().awaitUninterruptibly();
        } finally {
          closed.complete(null);
        }
      }

      @Override
      public void awaitClosed() {
        closed.join();
      }
    };
  }

  private Mono<Void> handle(HttpServerRequest request, HttpServerResponse response) {
    Method method;
    try {
      method = Method.valueOf(request.method().name());
    } catch (IllegalArgumentException e) {
      // A method the server doesn't know, rather than one a resource doesn't allow (RFC 9110 section 15.6.2)
      return response.status(HttpResponseStatus.NOT_IMPLEMENTED).send();
    }
    // A request with an invalid header or URI is rejected rather than repaired (RFC 9110 section 5.5, RFC 9113 section
    // 8.2.1)
    Headers headers;
    URI uri;
    try {
      headers = Headers.ofRequestEntries(request.requestHeaders().entries());
      uri = URI.create(request.uri());
    } catch (IllegalArgumentException e) {
      return response.status(HttpResponseStatus.BAD_REQUEST).send();
    }
    Mono<HttpRequest<byte[]>> message = request.receive().aggregate().asByteArray()
        .filter(body -> body.length > 0)
        .map(body -> new HttpRequest<>(method, uri, headers, body))
        .switchIfEmpty(Mono.fromSupplier(() -> new HttpRequest<>(method, uri, headers, null)));
    return exchange.respond(message)
        .flatMap(answer -> send(response, answer))
        .onErrorResume(_ -> failed(response));
  }

  /// Answers a request which failed with 500 Internal Server Error, unless its response has been started, e.g. as the
  /// client went away while it was sent, in which case the connection is closed, as the response can't be changed
  private static Mono<Void> failed(HttpServerResponse response) {
    if (response.hasSentHeaders()) {
      response.withConnection(Connection::dispose);
      return Mono.empty();
    }
    // Without the headers of the response which failed, of which some may have been added
    response.responseHeaders().clear();
    return response.status(HttpResponseStatus.INTERNAL_SERVER_ERROR).send();
  }

  private static Mono<Void> send(HttpServerResponse response, HttpResponse<byte[]> message) {
    response.status(HttpResponseStatus.valueOf(message.statusCode(), message.reasonPhrase()));
    message.headers().forEach(response::addHeader);
    return message.body() == null
        ? response.send()
        : response.send(Mono.just(Unpooled.wrappedBuffer(message.body()))).then();
  }

}
