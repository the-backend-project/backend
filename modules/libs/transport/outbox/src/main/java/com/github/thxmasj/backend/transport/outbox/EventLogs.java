package com.github.thxmasj.backend.transport.outbox;

import com.github.thxmasj.backend.core.EventLog;
import com.github.thxmasj.backend.core.EventType;
import java.util.List;
import java.util.Optional;

/// Reading the event log of an outbox request
final class EventLogs {

  private EventLogs() {}

  /// The data of the last effective event of any of the types, or empty if there is none
  static Optional<?> last(EventLog log, List<? extends EventType<?, ?>> eventTypes) {
    return lastType(log, eventTypes).flatMap(log::lastIfExists);
  }

  /// The type of the last effective event of any of the types, or empty if there is none
  static Optional<EventType<?, ?>> lastType(EventLog log, List<? extends EventType<?, ?>> eventTypes) {
    for (var event : log.effectiveEvents().reversed()) {
      for (EventType<?, ?> eventType : eventTypes) {
        if (eventType.id().equals(event.type().id()))
          return Optional.of(eventType);
      }
    }
    return Optional.empty();
  }
}
