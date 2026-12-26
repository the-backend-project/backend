package com.github.thxmasj.backend.http.outbox;

import static com.github.thxmasj.backend.http.outbox.HttpEventTypes.ConnectionDropped;
import static com.github.thxmasj.backend.http.outbox.HttpEventTypes.ConnectionFailed;
import static com.github.thxmasj.backend.http.outbox.HttpEventTypes.NoAccessToken;
import static com.github.thxmasj.backend.http.outbox.HttpEventTypes.ResponseTooLarge;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.internal.Debug;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpResponse;
import com.github.thxmasj.backend.transport.outbox.EventTypes;
import com.github.thxmasj.backend.transport.outbox.Transport;
import java.net.ConnectException;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.List;
import reactor.core.publisher.Mono;

/// Sends the requests of an outbox, with payloads of type `RQ`, with an [HttpClient], and gives their responses
final class HttpTransport<RQ> implements Transport<HttpRequest<RQ>, HttpResponse<byte[]>> {

  private final HttpClient client;
  private final DataType<RQ> requestPayloadType;

  HttpTransport(HttpClient client, DataType<RQ> requestPayloadType) {
    this.client = client;
    this.requestPayloadType = requestPayloadType;
  }

  @Override
  public Mono<HttpResponse<byte[]>> send(HttpRequest<RQ> request, Duration maxWait) {
    // Without the query and the user info, which may have secrets
    var uri = request.uri();
    Debug.log(ZonedDateTime.now() + ": Forwarding " + request.method() + " " + uri.getHost() + (uri.getPort() >= 0 ? ":" + uri.getPort() : "") + uri.getRawPath());
    return client.exchange(request.map(this::marshalled), maxWait);
  }

  /// The payload marshalled into the body, or no body for no payload, e.g. of a GET request
  private byte[] marshalled(RQ payload) {
    return payload != null ? requestPayloadType.marshal(payload) : null;
  }

  /// @throws IllegalArgumentException if the request has a header the client adds itself, e.g. `Authorization` of a
  ///                                  client with an access token, as it would be sent with both, or if its payload
  ///                                  can't be marshalled, as it would fail the same way at every attempt to send it
  @Override
  public HttpRequest<RQ> checked(HttpRequest<RQ> request) {
    for (String name : client.fixedHeaders())
      if (request.headers().contains(name))
        throw new IllegalArgumentException(
            "The request message has the header " + name + ", which the HTTP client of the outbox adds itself: " + request.requestLine()
        );
    try {
      marshalled(request.body());
    } catch (RuntimeException e) {
      throw new IllegalArgumentException(
          "The payload of the request message can't be marshalled: " + request.requestLine(),
          e
      );
    }
    return request;
  }

  @Override
  public List<EventType<Void, Void>> notSent() {
    return List.of(ConnectionFailed, NoAccessToken);
  }

  @Override
  public List<EventType<Void, Void>> maybeSent() {
    return List.of(ConnectionDropped, ResponseTooLarge);
  }

  /// `ConnectionFailed` for a connection which couldn't be made, `NoAccessToken` if no access token could be had,
  /// `ConnectionDropped` for a connection which broke once the request may have been sent, `ResponseTooLarge` for a
  /// response body larger than the client takes, and `TimeoutExpired` for a timeout of the client
  @Override
  public EventType<Void, Void> failure(Throwable failure) {
    return switch (failure) {
      case ConnectException _ -> ConnectionFailed;
      case HttpClient.NoAccessTokenException _ -> NoAccessToken;
      case HttpClient.ConnectionDroppedException _ -> ConnectionDropped;
      case HttpClient.ResponseTooLargeException _ -> ResponseTooLarge;
      case HttpClient.TimeoutException _ -> EventTypes.TimeoutExpired;
      default -> null;
    };
  }

}
