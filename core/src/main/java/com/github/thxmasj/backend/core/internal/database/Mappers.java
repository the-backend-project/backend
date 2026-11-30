package com.github.thxmasj.backend.core.internal.database;

import static java.util.stream.Collectors.toMap;

import static java.lang.String.format;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.joining;

import com.github.thxmasj.backend.core.Change;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.database.MappingFailure;
import com.github.thxmasj.backend.core.database.Row;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;

public class Mappers {

  /// The event types of an entity type by their ids, which are unique within it
  ///
  /// @throws IllegalStateException if two of the event types have the same id, which the state machine refuses when
  ///                               it is created
  public static Function<UUID, EventType<?, ?>> eventTypeMapper(List<EventType<?, ?>> eventTypes) {
    Map<UUID, EventType<?, ?>> byId = eventTypes.stream().collect(toMap(EventType::id, e -> e, (one, other) -> {
      throw new IllegalStateException("Event types " + one.name() + " and " + other.name() + " have the same id " + one.id());
    }));
    return byId::get;
  }

  /// Maps a row of an event of the entity type to the event as it is stored
  public static BiFunction<UUID, Row, Change.Event<?>> eventMapper(
      EntityType entityType,
      List<EventType<?, ?>> eventTypes,
      Clock clock
  ) {
    var eventTypeMapper = Mappers.eventTypeMapper(eventTypes);
    return (entityId, row) -> {
      UUID eventTypeId = row.get("Type", UUID.class);
      EventType<?, ?> eventType = eventTypeMapper.apply(eventTypeId);
      if (eventType == null)
        throw new MappingFailure(format(
            "No event type for type id %s. Have:\n%s",
            eventTypeId,
            eventTypes.stream().map(t -> t.id() + " -> " + t.name()).collect(joining("\n"))
        ));
      try {
        return new Change.Event<>(
            entityType,
            entityId,
            value(row, "EventNumber", Integer.class),
            eventType,
            ZonedDateTime.of(value(row, "Timestamp", LocalDateTime.class), clock.getZone()),
            row.get("Data", byte[].class)
        );
      } catch (Exception e) {
        throw new MappingFailure(e);
      }
    };
  }

  private static <T> T value(Row row, String name, Class<T> type) {
        return requireNonNull(row.get(name, type), format("No value for %s", name));
    }

}
