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
  public Mono<InputEvent<?>> execute(HttpRequest<byte[]> request, Duration timeLeft) {
    // Without the query and the user info, which may have secrets
    var uri = request.uri();
    Debug.log(ZonedDateTime.now() + ": Forwarding " + request.method() + " " + uri.getHost() + (uri.getPort() >= 0 ? ":" + uri.getPort() : "") + uri.getRawPath());
    // An exception the client throws rather than giving a Mono goes to failed, as one in the Mono does: a client may
    // have sent the request before it throws. The client may wait for an access token until shortly before the
    // action's timeout passes.
    return forwarder.exchange(request, timeLeft)
        .<InputEvent<?>>map(response -> new InputEvent<>(ResponseReceived, response))
        .onErrorResume(ConnectException.class, _ -> Mono.just(new InputEvent<>(ConnectionFailed, null)))
        .onErrorResume(
            HttpClient.AccessTokenUnavailableException.class,
            _ -> Mono.just(new InputEvent<>(NoAccessToken, null))
        )
        .onErrorResume(HttpClient.ConnectionDroppedException.class, _ -> Mono.just(new InputEvent<>(ConnectionDropped, null)));
  }

  /// The outcome of a failure which [#execute] doesn't tell itself:
  ///
  /// - `NotSentInTime` if the action wasn't run ([Action.NotRun]), as the inflight timeout had passed before the
  ///   request could be sent, so it certainly wasn't. It races the delayed `TimeoutExpired` at the same timeout, which
  ///   is due already, so the request may end up as one which timed out.
  /// - `SendNotScheduled` if the action couldn't be started ([Action.NotStarted]), as the scheduler refused it, e.g.
  ///   under load or while the instance shuts down, so the request certainly wasn't sent.
  /// - `TimeoutExpired` for a timeout, of the HTTP client ([HttpClient.TimeoutException]) or of the action, as the
  ///   request may have been sent but no response came in time.
  /// - `ExchangeFailed` for any other failure, also an exception the client throws rather than giving a [Mono], as a
  ///   client may have sent the request before it throws, so the request may have been handled: the safe side for an
  ///   outbox which sends it at most once.
  ///
  /// Both outboxes handle all four from `InFlight`, `NotSentInTime` and `SendNotScheduled` as `ConnectionFailed` and
  /// `ExchangeFailed` as `TimeoutExpired`.
  @Override
  public InputEvent<?> failed(Throwable failure) {
    if (failure instanceof Action.NotRun)
      return new InputEvent<>(NotSentInTime, null);
    if (failure instanceof Action.NotStarted)
      return new InputEvent<>(SendNotScheduled, null);
    if (failure instanceof java.util.concurrent.TimeoutException || failure instanceof HttpClient.TimeoutException)
      return new InputEvent<>(TimeoutExpired, null);
    return new InputEvent<>(ExchangeFailed, null);
  }
}
