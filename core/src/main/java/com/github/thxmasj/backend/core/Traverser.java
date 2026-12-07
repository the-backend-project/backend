package com.github.thxmasj.backend.core;

import static com.github.thxmasj.backend.core.EntityType.Begin;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.rollbackOn;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.statusOn;
import static com.github.thxmasj.backend.core.Tuples.tuple;
import static java.util.stream.Collectors.joining;

import com.github.thxmasj.backend.core.Tuples.Tuple2;
import com.github.thxmasj.backend.core.internal.Debug;
import com.github.thxmasj.backend.core.internal.EntityTypes;
import com.github.thxmasj.backend.core.internal.EventTypes;
import java.util.List;
import java.util.Map;

/// The transitions of an entity type, taken by an entity: its current state, found from its event log, and the
/// transition an event takes from it. The transitions are checked before, by [EntityTypeChecks].
class Traverser {

  private final Map<State, List<TransitionModel<?, ?>>> transitions;
  private final LogWalker walker;
  /// Whether entities of the session only are of the entity type: all of them if it is not stored, and those an event
  /// not stored creates otherwise
  private final boolean hasEntitiesOfTheSessionOnly;

  Traverser(EntityType entityType) {
    this.transitions = entityType.transitions();
    this.walker = new LogWalker(entityType, transitions);
    this.hasEntitiesOfTheSessionOnly = !EntityTypes.stored(entityType) || transitions.getOrDefault(Begin, List.of()).stream()
        .flatMap(transition -> transition.leaves().stream())
        .anyMatch(leaf -> !EventTypes.stored(leaf.eventType()));
  }

  /// Whether entities of the session only are of the entity type, which the later transactions of a session find among
  /// the events of the earlier ones
  boolean hasEntitiesOfTheSessionOnly() {
    return hasEntitiesOfTheSessionOnly;
  }

  /// The steps of the effective events of the log, see [LogWalker#effective(EventLog)]
  List<LogWalker.Step> effective(EventLog eventLog) {
    return walker.effective(eventLog);
  }

  /// The steps of all the events of the log, rolled back ones and rollbacks included, see [LogWalker#walk(EventLog)]
  LogWalker.Walk walk(EventLog eventLog) {
    return walker.walk(eventLog);
  }

  /// The state the effective events of the log took the entity to
  public State currentState(EventLog eventLog) {
    return LogWalker.state(walker.effective(eventLog));
  }

  /// The current state of the entity, and the transition from it of an event of the type triggered on it, or null if
  /// there is none
  public Tuple2<State, TransitionModel<?, ?>> accept(EventLog eventLog, EventType<?, ?> eventType) {
    var currentState = currentState(eventLog);
    var t = findTransitionForTriggeredEvent(eventType, transitions.getOrDefault(currentState, List.of()));
    if (t != null && eventType == BuiltinEventTypes.EventsRolledBack)
      Debug.log("Using custom rollback transition for entity " + eventLog.entityType().name() + ": " + t + "\nAll transitions:\n" + transitions.values().stream().flatMap(List::stream).map(Object::toString).collect(joining("\n")));
    if (t == null && eventType == BuiltinEventTypes.EventsRolledBack)
      t = rollbackOn(BuiltinEventTypes.EventsRolledBack);
    else if (t == null && eventType == BuiltinEventTypes.StatusLookedUp)
      t = statusOn();
    return tuple(currentState, t);
  }

  private TransitionModel<?, ?> findTransitionForTriggeredEvent(EventType<?, ?> eventType, List<TransitionModel<?, ?>> transitions) {
    for (var transition : transitions) {
      if (transition.eventType().equals(eventType)) {
        return transition;
      }
    }
    return null;
  }
}
