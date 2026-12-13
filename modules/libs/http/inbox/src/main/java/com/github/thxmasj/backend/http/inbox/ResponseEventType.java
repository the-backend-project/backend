package com.github.thxmasj.backend.http.inbox;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.http.HttpDataType;
import com.github.thxmasj.backend.http.HttpResponse;
import com.github.thxmasj.backend.transport.inbox.ReplyEventType;
import java.util.UUID;

/// An event type an application triggers on an HTTP inbox request to respond to it, with the HTTP response as its reply
///
/// @param <I> the data of the event
public class ResponseEventType<I> extends ReplyEventType<I, HttpResponse<byte[]>> {

  public ResponseEventType(String name, UUID id, DataType<I> inputDataType) {
    super(name, id, inputDataType, HttpDataType.forResponse());
  }
}
