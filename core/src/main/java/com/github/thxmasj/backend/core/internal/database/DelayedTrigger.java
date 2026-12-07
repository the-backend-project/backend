package com.github.thxmasj.backend.core.internal.database;

import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EventType;
import java.time.LocalDateTime;
import java.util.UUID;

/// @param nextAttemptAt the deadline taking the trigger gave it, as stored, in the zone of the state machine's clock.
///                      Kept as it was read, not converted to a zoned time, as a deadline in a gap of the zone, e.g. on
///                      the night the clocks go forward, would come back as another one, which deletes no trigger.
public record DelayedTrigger<T>(
    UUID entityId,
    EntityType entityType,
    int eventNumber,
    EventType<T, ?> eventType,
    T data,
    LocalDateTime nextAttemptAt,
    String correlationId
) {

  /// The trigger without its data, which may be a secret, as it is written e.g. in debug output
  @Override
  public String toString() {
    return "DelayedTrigger[" + entityType.name() + ":" + entityId + ":" + eventNumber + ":" + eventType.name() + ", next attempt at " + nextAttemptAt + "]";
  }

}
