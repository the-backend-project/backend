package com.github.thxmasj.backend.http.inbox;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EventReference;
import com.github.thxmasj.backend.core.Tuples.Tuple2;
import com.github.thxmasj.backend.http.HttpDataType;
import com.github.thxmasj.backend.http.HttpResponse;
import com.github.thxmasj.backend.transport.inbox.ReplyEventType;
import java.util.UUID;

/// An event type an application triggers on an HTTP inbox request to respond to it, with the HTTP response as its reply
///
/// @param <I> the data of the event
public class ResponseEventType<I> extends ReplyEventType<I, HttpResponse<byte[]>> {

  /// The output data type of every response event type, by which the response of a request is found in its event log
  public static final DataType<Tuple2<HttpResponse<byte[]>, EventReference>> outputDataType =
      ReplyEventType.outputDataType(HttpDataType.forResponse());

  public ResponseEventType(String name, UUID id, DataType<I> inputDataType) {
    super(name, id, inputDataType, HttpDataType.forResponse());
  }
}
