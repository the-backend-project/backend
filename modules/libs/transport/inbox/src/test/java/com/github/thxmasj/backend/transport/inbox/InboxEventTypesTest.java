package com.github.thxmasj.backend.transport.inbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EventType;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/// The event types of an inbox of messages, replies and refusals that are plain strings
public class InboxEventTypesTest {

  private final InboxEventTypes<String, String, String> eventTypes = InboxEventTypes.of(
      DataType.string(),
      DataType.string(),
      DataType.string()
  );

  private List<EventType<?, ?>> all() {
    return Arrays.stream(InboxEventTypes.class.getRecordComponents())
        .<EventType<?, ?>>map(component -> {
          try {
            return (EventType<?, ?>) component.getAccessor().invoke(eventTypes);
          } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
          }
        })
        .toList();
  }

  @Test
  public void idsAreUnique() {
    List<UUID> ids = all().stream().map(EventType::id).toList();

    assertThat(ids).doesNotHaveDuplicates();
  }

  @Test
  public void replyEventTypesShareTheOutputDataTypeOfTheReply() {
    var outputDataType = DataType.tuple(DataType.string(), DataType.eventReference());

    assertThat(List.of(
        eventTypes.requestCompleted(),
        eventTypes.rollbackRequestCompleted(),
        eventTypes.invalidRequestCompleted(),
        eventTypes.failedRequestCompleted()
    )).allSatisfy(eventType -> assertThat(eventType.outputDataType()).isEqualTo(outputDataType));
  }

  @Test
  public void messagesRepliesAndRefusalsAreStoredWithTheGivenDataTypes() {
    assertThat(eventTypes.requestReceived().inputDataType()).isEqualTo(DataType.string());
    assertThat(eventTypes.duplicatedRequestCompleted().outputDataType()).isEqualTo(DataType.string());
    assertThat(eventTypes.requestRejectedAsUnauthorized().inputDataType()).isEqualTo(DataType.string());
  }
}
