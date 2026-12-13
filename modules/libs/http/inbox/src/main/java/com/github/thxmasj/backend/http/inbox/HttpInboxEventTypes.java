package com.github.thxmasj.backend.http.inbox;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.http.HttpDataType;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpResponse;
import com.github.thxmasj.backend.transport.inbox.InboxEventTypes;

/// The event types of the HTTP inbox requests, stored as HTTP requests and responses, made once for the constants of
/// [HttpInbox]
final class HttpInboxEventTypes {

  static final InboxEventTypes<HttpRequest<byte[]>, HttpResponse<byte[]>, Refused> INSTANCE = InboxEventTypes.of(
      HttpDataType.forRequest(),
      HttpDataType.forResponse(),
      DataType.json(Refused.class)
  );

  private HttpInboxEventTypes() {}
}
