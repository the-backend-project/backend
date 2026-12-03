package com.github.thxmasj.backend.http.outbox;

import static com.github.thxmasj.backend.http.outbox.EventTypes.*;

import com.github.thxmasj.backend.core.*;
import com.github.thxmasj.backend.http.*;
import com.github.thxmasj.backend.core.internal.Debug;
import java.net.*;
import java.time.Duration;
import java.time.ZonedDateTime;
import reactor.core.publisher.*;

/// Sends the request of an outbox with its HTTP client. Its timeout, how long its outcome may take, is computed from
/// the timeouts of the client, which differ by client, so there is a forward action for each (see [#of]).
abstract sealed class ForwardAction implements Action<HttpRequest<byte[]>> {

  private final HttpClient forwarder;

  ForwardAction(HttpClient forwarder) {
    this.forwarder = forwarder;
  }

  /// The forward action of the client
  ///
  /// @param inflightTimeout the inflight timeout of the outbox, after which the outbox request moves on without the
  ///                        outcome, taken as the timeout of what the client doesn't bound itself
  static ForwardAction of(HttpClient forwarder, Duration inflightTimeout) {
    return switch (forwarder) {
      case JdkHttpClient jdk -> new Jdk(jdk);
      case NettyHttpClient netty -> new Netty(netty, inflightTimeout);
      // A null forwarder, which never sends, e.g. of an outbox in a model only drawn, is as one whose timeouts
      // aren't known
      case null, default -> new Other(forwarder, inflightTimeout);
    };
  }

  @Override
  public String name() {return "Forward";}

  /// The request message, made in the transition dispatching it, so that one which can't be sent fails the transition,
  /// before it is stored or sent
  ///
  /// @throws IllegalArgumentException if the message has a header the forwarder adds itself, e.g. `Authorization` of a
  ///                                  client with an access token, as it would be sent with both
  HttpRequest<byte[]> message(HttpRequest<byte[]> request) {
    for (String name : forwarder.fixedHeaders())
      if (request.headers().contains(name))
        throw new IllegalArgumentException(
            "The request message has the header " + name + ", which the HTTP client of the outbox adds itself: " + request.requestLine()
        );
    return request;
  }

  @Override
  public Mono<InputEvent<?>> execute(HttpRequest<byte[]> request) {
    // Without the query and the user info, which may have secrets
    var uri = request.uri();
    Debug.log(ZonedDateTime.now() + ": Forwarding " + request.method() + " " + uri.getHost() + (uri.getPort() >= 0 ? ":" + uri.getPort() : "") + uri.getRawPath());
    return forwarder.exchange(request)
        .<InputEvent<?>>map(response -> new InputEvent<>(ResponseReceived, response))
        .onErrorResume(ConnectException.class, _ -> Mono.just(new InputEvent<>(ConnectionFailed, null)));
  }

  /// Forwards with a [JdkHttpClient]: connecting, and then the request until its response is received
  static final class Jdk extends ForwardAction {

    private final Duration timeout;

    Jdk(JdkHttpClient forwarder) {
      super(forwarder);
      this.timeout = forwarder.connectTimeout().plus(forwarder.requestTimeout());
    }

    @Override
    public Duration timeout() {
      return timeout;
    }
  }

  /// Forwards with a [NettyHttpClient]: acquiring a connection from the pool, connecting, and then the request until
  /// its response is received. A client without a response timeout waits for the response as long as the outbox does.
  static final class Netty extends ForwardAction {

    private final Duration timeout;

    Netty(NettyHttpClient forwarder, Duration inflightTimeout) {
      super(forwarder);
      this.timeout = forwarder.poolAcquireTimeout()
          .plus(forwarder.connectTimeout())
          .plus(forwarder.responseTimeout().orElse(inflightTimeout));
    }

    @Override
    public Duration timeout() {
      return timeout;
    }
  }

  /// Forwards with another client, whose timeouts aren't known, so the outcome is waited for as long as the outbox does
  static final class Other extends ForwardAction {

    private final Duration timeout;

    Other(HttpClient forwarder, Duration inflightTimeout) {
      super(forwarder);
      this.timeout = inflightTimeout;
    }

    @Override
    public Duration timeout() {
      return timeout;
    }
  }
}
