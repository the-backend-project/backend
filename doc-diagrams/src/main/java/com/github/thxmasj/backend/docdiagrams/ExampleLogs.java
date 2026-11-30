package com.github.thxmasj.backend.docdiagrams;

import static com.github.thxmasj.backend.core.EntityType.Begin;
import static java.util.stream.Collectors.joining;

import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.Event;
import com.github.thxmasj.backend.core.EventLog;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.State;
import com.github.thxmasj.backend.core.TransitionModel;
import com.github.thxmasj.backend.core.internal.EventTypes;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

/// Event logs of the examples, for their sequence diagrams. The event types of the inbox and outbox entity types are
/// created with the entity types, so a log is given by the names of its events, each one of an event the entity can
/// store in the state the events before it took it to, and the number of the transaction storing it, as the events of a
/// transaction have its timestamp. The events have no data, which the diagram doesn't show.
final class ExampleLogs {

  private ExampleLogs() {}

  private static final ZonedDateTime time = ZonedDateTime.of(2026, 11, 26, 12, 0, 0, 0, ZoneOffset.UTC);

  /// An event of a log, by its name, stored by the transaction with the number
  record Entry(int transaction, String name) {}

  static Entry at(int transaction, String name) {
    return new Entry(transaction, name);
  }

  static EventLog log(EntityType entityType, Entry... entries) {
    UUID entityId = UUID.nameUUIDFromBytes(entityType.name().getBytes());
    List<Event<?>> events = new ArrayList<>();
    State state = Begin;
    for (Entry entry : entries) {
      String name = entry.name();
      State from = state;
      TransitionModel<?, ?> transition = entityType.transitions().getOrDefault(from, List.of()).stream()
          .flatMap(ExampleLogs::leaves)
          .filter(leaf -> leaf.eventType().name().equals(name))
          .findFirst()
          .orElseThrow(() -> new IllegalArgumentException(String.format(
              "%s stores no %s from %s, but one of: %s",
              entityType.name(),
              name,
              from.name(),
              entityType.transitions().getOrDefault(from, List.of()).stream()
                  .flatMap(ExampleLogs::leaves)
                  .map(leaf -> leaf.eventType().name())
                  .distinct()
                  .collect(joining(", "))
          )));
      if (!EventTypes.stored(transition.eventType()))
        throw new IllegalArgumentException(entityType.name() + " never stores " + name + ", whose type isn't stored");
      events.add(event(entityId, events.size() + 1, transition.eventType(), entry.transaction()));
      if (transition.toState() != null)
        state = transition.toState();
    }
    return new EventLog(entityType, entityId, List.copyOf(events));
  }

  private static <T> Event<T> event(UUID entityId, int number, EventType<?, T> type, int transaction) {
    return new Event<>(entityId, number, type, time.plusSeconds(transaction), null);
  }

  private static Stream<TransitionModel<?, ?>> leaves(TransitionModel<?, ?> transition) {
    if (transition.filters().isEmpty())
      return Stream.of(transition);
    return transition.filters().stream().flatMap(filter -> leaves(filter.alternative().model()));
  }

}
