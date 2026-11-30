package com.github.thxmasj.backend.core.internal;

import static java.util.stream.Collectors.toMap;

import com.github.thxmasj.backend.core.BuiltinEventTypes;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.TransitionModel;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

/// The event types of transitions
public final class EventTypes {

  private EventTypes() {}

  /// Whether the events of the type are stored, as they are unless it is an [EventType.NotStored]
  public static boolean stored(EventType<?, ?> eventType) {
    return !(eventType instanceof EventType.NotStored);
  }

  /// The event types by their ids. The ids of event types are unique within an entity type only (see [EventType]), so
  /// of event types of several entity types with the same id, the first one is given: for an event type whose entity
  /// type isn't known, which is only used for its id and name.
  public static Map<UUID, EventType<?, ?>> byId(List<EventType<?, ?>> eventTypes) {
    return Collections.unmodifiableMap(eventTypes.stream().collect(toMap(EventType::id, e -> e, (first, _) -> first)));
  }

  /// The event type of the transition and those of the alternatives of its filters
  public static List<EventType<?, ?>> eventTypesFor(TransitionModel<?, ?> transition) {
    ArrayList<EventType<?, ?>> eventTypes = new ArrayList<>();
    eventTypes.add(transition.eventType());
    transition.filters().stream().map(f -> f.alternative().model()).map(EventTypes::eventTypesFor).forEach(eventTypes::addAll);
    return Collections.unmodifiableList(eventTypes);
  }

  /// The event types of the transitions of each entity type, including the builtin event types
  public static Map<EntityType, List<EventType<?, ?>>> eventTypesByEntityType(List<EntityType> entityTypes) {
    return entityTypes.stream().collect(toMap(m -> m, m -> eventTypes(m.transitions().values())));
  }

  /// The event types of the transitions of all entity types, including the builtin event types
  public static List<EventType<?, ?>> eventTypes(List<EntityType> entityTypes) {
    return eventTypes(entityTypes.stream().flatMap(m -> m.transitions().values().stream()).toList());
  }

  private static List<EventType<?, ?>> eventTypes(Collection<List<TransitionModel<?, ?>>> transitions) {
    return Stream.concat(
            BuiltinEventTypes.ALL.stream(),
            transitions.stream().flatMap(List::stream).flatMap(t -> eventTypesFor(t).stream())
        )
        .distinct()
        .toList();
  }
}
