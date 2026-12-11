package com.github.thxmasj.backend.http.outbox;

/// Outbox requests sending HTTP requests with an [HttpClient]. They are the outbox requests of
/// `com.github.thxmasj.backend.messaging.outbox`, `AtLeastOnce` and `AtMostOnce`, with HTTP requests as their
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

}
