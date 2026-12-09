package com.github.thxmasj.backend.http.outbox;

import static com.github.thxmasj.backend.http.outbox.EventTypes.*;

import com.github.thxmasj.backend.core.*;
import com.github.thxmasj.backend.http.*;
import com.github.thxmasj.backend.core.internal.Debug;
import java.net.*;
import java.time.Duration;
import java.time.ZonedDateTime;
import reactor.core.publisher.*;

class ForwardAction implements Action<HttpRequest<byte[]>> {

  private final HttpClient forwarder;
  private final Duration inflightTimeout;

  /// @param inflightTimeout the inflight timeout of the outbox, the timeout of the action
  public ForwardAction(HttpClient forwarder, Duration inflightTimeout) {
    this.forwarder = forwarder;
    this.inflightTimeout = inflightTimeout;
  }

  @Override
  public String name() {return "Forward";}

  /// The inflight timeout of the outbox. An outbox request moves on by then at the latest: the action gives
  /// `TimeoutExpired` (see [#failed]) if it has no response then. The delayed `TimeoutExpired` at the same time is the
  /// safety net for an instance which stops before the action has run. Whichever outcome is stored first wins, and
  /// one which comes later is dropped, as the first took its number.
  @Override
  public Duration timeout() {
    return inflightTimeout;
  }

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
    Mono<HttpResponse<byte[]>> exchange;
    try {
      exchange = forwarder.exchange(request);
    } catch (RuntimeException e) {
      // Refused by the client as it was given it, e.g. a URI or header it doesn't support, so certainly not sent. Only
      // the class of the exception is logged, as its message may have the URI, with the query and the user info.
      Debug.log("The request couldn't be sent, as the HTTP client refused it: " + e.getClass().getName());
      return Mono.just(new InputEvent<>(ConnectionFailed, null));
    }
    return exchange
        .<InputEvent<?>>map(response -> new InputEvent<>(ResponseReceived, response))
        .onErrorResume(ConnectException.class, _ -> Mono.just(new InputEvent<>(ConnectionFailed, null)))
        .onErrorResume(HttpClient.ConnectionDroppedException.class, _ -> Mono.just(new InputEvent<>(ConnectionDropped, null)));
  }

  /// `ConnectionFailed` if the action wasn't run ([Action.NotRun]), as the inflight timeout had passed before the
  /// request could be sent, so it certainly wasn't, as for a connection which couldn't be made or a request the client
  /// refused as it was given it, by throwing rather than giving a [Mono] (see [#execute]). Otherwise `TimeoutExpired`,
  /// as the request may have been sent but no response came, e.g. at a timeout of the HTTP client
  /// ([HttpClient.TimeoutException]) or of the action. So is any other failure of the exchange, which the client
  /// doesn't tell is one before sending, as the request may have been handled: the safe side for an outbox which sends
  /// it at most once. Both outboxes handle both from `InFlight`.
  @Override
  public InputEvent<?> failed(Throwable failure) {
    return new InputEvent<>(failure instanceof Action.NotRun ? ConnectionFailed : TimeoutExpired, null);
  }
}
