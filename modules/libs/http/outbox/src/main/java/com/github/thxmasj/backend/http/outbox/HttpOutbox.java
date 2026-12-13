package com.github.thxmasj.backend.http.outbox;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EventLog;
import com.github.thxmasj.backend.http.HttpDataType;
import com.github.thxmasj.backend.http.HttpResponse;
import com.github.thxmasj.backend.transport.outbox.OutboxRequest;
import java.util.Optional;

/// Outbox requests sending HTTP requests with an [HttpClient]. They are the outbox requests of
/// `com.github.thxmasj.backend.transport.outbox`, `AtLeastOnce` and `AtMostOnce`, with HTTP requests as their
/// messages and HTTP responses as their replies, built by the builders here, which tell a response by its status code
/// and body:
///
/// ```java
/// AtLeastOnce<HttpRequest<Order>> SendOrder = HttpOutbox.atLeastOnce()
///     .requestPayloadType(DataType.json(Order.class))
///     .responsePayloadType(DataType.none())
///     .forwarder(client)
///     ...
///     .build("SendOrder", UUID.fromString("..."));
/// ```
public final class HttpOutbox {

  private HttpOutbox() {}

  public static HttpAtLeastOnceBuilder.RequestPayloadTypeStep atLeastOnce() {
    return HttpAtLeastOnceBuilder.create();
  }

  public static HttpAtMostOnceBuilder.RequestPayloadTypeStep atMostOnce() {
    return HttpAtMostOnceBuilder.create();
  }

  /// The last response to an HTTP outbox request that is stored, as stored, e.g. masked: with the payload the content
  /// parser made of it if it was valid, and with the body as bytes if it wasn't (see `OutboxRequest.reply(..)`). Empty
  /// if no response is stored.
  ///
  /// @throws IllegalArgumentException if the outbox request isn't one of HTTP built here
  public static Optional<HttpResponse<?>> response(OutboxRequest<?> request, EventLog log) {
    requestPayloadType(request);
    return request.reply(log).map(reply -> {
      if (!(reply instanceof HttpResponse<?> response))
        throw new IllegalArgumentException("The reply of the outbox request " + request.name() + " isn't an HTTP response: " + reply);
      return response;
    });
  }

  /// The data type of the payloads of the requests of an HTTP outbox request, as given to `requestPayloadType`, e.g. to
  /// tell apart the requests of a process by what they carry
  ///
  /// @throws IllegalArgumentException if the outbox request isn't one of HTTP built here
  public static DataType<?> requestPayloadType(OutboxRequest<?> request) {
    return HttpDataType.requestPayloadType(request.messageType()).orElseThrow(() -> new IllegalArgumentException(
        "The outbox request " + request.name() + " doesn't send HTTP requests with a payload type"
    ));
  }

}
