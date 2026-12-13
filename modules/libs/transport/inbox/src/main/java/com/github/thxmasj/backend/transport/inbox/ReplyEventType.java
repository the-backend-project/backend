package com.github.thxmasj.backend.transport.inbox;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EventReference;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.Tuples.Tuple2;
import java.util.UUID;

/// An event type an application triggers on an inbox request to complete it, whose output is the reply of the message,
/// of type `R`, and the reference to the event the message caused, e.g. an HTTP response for HTTP. Its output data type
/// is the same for every reply event type of a transport, so the reply is found in an event log by it.
///
/// @param <I> the data of the event
/// @param <R> the reply
public class ReplyEventType<I, R> implements EventType<I, Tuple2<R, EventReference>> {

  private final String name;
  private final UUID id;
  private final DataType<I> inputDataType;
  private final DataType<Tuple2<R, EventReference>> outputDataType;

  public ReplyEventType(String name, UUID id, DataType<I> inputDataType, DataType<R> replyType) {
    this.name = name;
    this.id = id;
    this.inputDataType = inputDataType;
    this.outputDataType = outputDataType(replyType);
  }

  /// The output data type of the reply event types of the replies of the type
  public static <R> DataType<Tuple2<R, EventReference>> outputDataType(DataType<R> replyType) {
    return DataType.tuple(replyType, DataType.eventReference());
  }

  @Override
  public String name() {
    return name;
  }

  @Override
  public UUID id() {
    return id;
  }

  @Override
  public DataType<I> inputDataType() {
    return inputDataType;
  }

  @Override
  public DataType<Tuple2<R, EventReference>> outputDataType() {
    return outputDataType;
  }
}
