package com.github.thxmasj.backend.http.outbox;

import static com.github.thxmasj.backend.core.EventType.of;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.http.HttpDataType;
import com.github.thxmasj.backend.http.HttpResponse;
import java.util.UUID;

public interface EventTypes {

  EventType<Void, Void> ServiceFoundUnavailable = of("Service found unavailable", UUID.fromString("f91e560f-ba7b-4e14-976a-82e592a627f5"));
  EventType<String, String>
      InvalidResponseReceived = of("Invalid response received", UUID.fromString("450679ab-bc60-46cb-bb97-d171c34c2750"), DataType.string());

  EventType<HttpResponse<byte[]>, Void> ResponseReceived = EventType.of(
      "Response received",
      UUID.fromString("cd730efa-286d-4e29-b8bf-55df708fe889"),
      HttpDataType.forResponse(),
      DataType.none()
  );
  EventType<Void, Void> TimeoutExpired = EventType.of(
      "Timeout expired",
      UUID.fromString("7ff41071-2411-405d-acf2-c3b66823f17d")
  );
  EventType<Void, Void> ConnectionFailed = EventType.of(
      "Connection failed",
      UUID.fromString("14be9085-1f7c-427c-9963-2c72cdc0888f")
  );
  EventType<Void, Void> ConnectionDropped = EventType.of(
      "Connection dropped",
      UUID.fromString("94ba4ab3-3b87-4ceb-9fd3-0e8ab0c21a34")
  );
  /// The exchange failed otherwise than by a connection which couldn't be made or dropped, or a timeout, e.g. as the
  /// HTTP client threw an exception, so the request may have been sent and handled, as for a connection which dropped
  EventType<Void, Void> ExchangeFailed = EventType.of(
      "Exchange failed",
      UUID.fromString("d55fb94a-c422-4d5a-a329-da1c897fa3e4")
  );

}
