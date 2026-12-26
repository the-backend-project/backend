package com.github.thxmasj.backend.http.outbox;

import com.github.thxmasj.backend.core.EventType;
import java.util.UUID;

/// The event types of the failures of an HTTP request, besides those every outbox has (see
/// `com.github.thxmasj.backend.transport.outbox.EventTypes`)
public interface HttpEventTypes {

  /// No connection could be made, so the request wasn't sent
  EventType<Void, Void> ConnectionFailed = EventType.of(
      "Connection failed",
      UUID.fromString("14be9085-1f7c-427c-9963-2c72cdc0888f")
  );
  /// The connection broke after it was made, e.g. as the peer closed it before the whole response came, so the request
  /// may have been sent and handled
  EventType<Void, Void> ConnectionDropped = EventType.of(
      "Connection dropped",
      UUID.fromString("94ba4ab3-3b87-4ceb-9fd3-0e8ab0c21a34")
  );
  /// The response body was larger than the HTTP client takes (see `NettyHttpClientBuilder.maxResponseBodySize`), so the
  /// request was sent and handled, but its response wasn't read
  EventType<Void, Void> ResponseTooLarge = EventType.of(
      "Response too large",
      UUID.fromString("0d6492cf-d7ec-42e0-83cf-b0a6c7a4fedf")
  );
  /// No access token could be had for the request, e.g. as the token endpoint is unavailable or refuses the client's
  /// credentials, so it wasn't sent
  EventType<Void, Void> NoAccessToken = EventType.of(
      "No access token",
      UUID.fromString("7269b412-d591-410d-9a16-848a73a5690b")
  );

}
