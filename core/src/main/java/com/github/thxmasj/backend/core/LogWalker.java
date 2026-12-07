package com.github.thxmasj.backend.core;

import static com.github.thxmasj.backend.core.EntityType.Begin;
import static java.util.stream.Collectors.joining;

import com.github.thxmasj.backend.core.EventType.Rollback;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/// The steps of the event logs of an entity type through its transitions, found in one place for the state machine,
/// which needs the current state of an entity and the transitions of its events, and for [Replay], which draws them.
///
/// An event doesn't record what caused it, so the transition each event took is found from the state the events before
/// it took the entity to. A transition with choices stores the event of the alternative it chose, so the transition of
/// an event is the path from the transition of the state to that alternative, whose triggers and actions are all those
/// of the event. Several paths from a state may store the same event type, e.g. the same rejection in several choices,
/// but [EntityTypeChecks] refuses those which differ in what is found from the log: their target states, reverse
/// models, triggers, delayed triggers and actions. So the first of them is taken.
///
/// A rollback to event number `n` takes the entity back to its state after event `n`, with the events effective then,
/// as [EventLog#effectiveEvents()] gives them: a rollback to an event after an earlier rollback restores the events that
/// rollback rolled back.
final class LogWalker {

  private final EntityType entityType;
  /// The first path from each state to each event type
  private final Map<State, Map<EventType<?, ?>, List<TransitionModel<?, ?>>>> paths = new HashMap<>();

  LogWalker(EntityType entityType) {
    this(entityType, entityType.transitions());
  }

  /// @param transitions the transitions of the entity type, which [EntityType#transitions()] may create anew on each
  ///                    call
  LogWalker(EntityType entityType, Map<State, List<TransitionModel<?, ?>>> transitions) {
    this.entityType = entityType;
    transitions.forEach((state, fromState) -> {
      var byEventType = new LinkedHashMap<EventType<?, ?>, List<TransitionModel<?, ?>>>();
      for (var transition : fromState)
        paths(transition).forEach(path -> byEventType.putIfAbsent(path.getLast().eventType(), path));
      paths.put(state, byEventType);
    });
  }

  /// An event of a log, with the path of transitions it took, the state of the entity before and after it, and for a
  /// rollback the steps it rolled back
  ///
  /// @param path       the transitions from the transition of the state to the one of the event, which is the last
  /// @param from       the state the events before it took the entity to
  /// @param to         the state after it: the target state of its transition, or for a rollback the state after the
  ///                   event rolled back to
  /// @param rolledBack for a rollback, the steps of the events it rolled back, which were effective before it and aren't
  ///                   after it, latest first
  record Step(Event<?> event, List<TransitionModel<?, ?>> path, State from, State to, List<Step> rolledBack) {

    /// The transition of the event
    TransitionModel<?, ?> transition() {
      return path.getLast();
    }

    boolean isRollback() {
      return event.type() instanceof Rollback;
    }
  }

  /// The steps of a log
  static final class Walk {

    private final List<Step> steps;
    /// The effective steps after each event, by its number
    private final TreeMap<Integer, Effective> after;
    private final Effective effective;
    private final State state;
    private List<Step> effectiveSteps;
    private Set<Step> effectiveSet;

    private Walk(List<Step> steps, TreeMap<Integer, Effective> after, Effective effective, State state) {
      this.steps = steps;
      this.after = after;
      this.effective = effective;
      this.state = state;
    }

    /// The steps of all the events, in the order of the log
    List<Step> steps() {
      return steps;
    }

    /// The current state of the entity, after the effective events
    State state() {
      return state;
    }

    /// The steps of the effective events, those of [EventLog#effectiveEvents()], in the order of the log
    List<Step> effective() {
      if (effectiveSteps == null)
        effectiveSteps = Effective.steps(effective);
      return effectiveSteps;
    }

    /// The step of the event with the number
    Optional<Step> step(int eventNumber) {
      for (var step : steps.reversed())
        if (step.event().eventNumber() == eventNumber)
          return Optional.of(step);
      return Optional.empty();
    }

    /// Whether the event of the step isn't effective, as a rollback rolled it back and no later rollback restored it.
    /// Not a rollback, which is never effective itself.
    boolean isRolledBack(Step step) {
      if (effectiveSet == null) {
        effectiveSet = Collections.newSetFromMap(new IdentityHashMap<>());
        effectiveSet.addAll(effective());
      }
      return !step.isRollback() && !effectiveSet.contains(step);
    }

    /// The steps a rollback to the event number would roll back now: the effective ones which weren't effective after
    /// that event, latest first
    List<Step> rollingBack(int toNumber) {
      return rolledBack(effective, effectiveAfter(after, toNumber));
    }
  }

  /// The effective steps, latest first, as a list which shares the steps before the last with the one it was made from
  private record Effective(Step last, Effective before) {

    static List<Step> steps(Effective effective) {
      var steps = new ArrayList<Step>();
      for (var e = effective; e != null; e = e.before())
        steps.add(e.last());
      return Collections.unmodifiableList(steps.reversed());
    }
  }

  /// The steps of the log
  ///
  /// @throws IllegalStateException if an event of the log has no transition from the state the events before it took
  ///                               the entity to, e.g. one of another version of the application
  Walk walk(EventLog log) {
    var steps = new ArrayList<Step>(log.events().size());
    var after = new TreeMap<Integer, Effective>();
    Effective effective = null;
    State state = Begin;
    for (Event<?> event : log.events()) {
      var path = path(state, event.type());
      Step step;
      if (event.type() instanceof Rollback rollbackType) {
        int toNumber = Event.unmarshal(rollbackType, event.data()).toNumber();
        int actualToNumber = toNumber >= 0 ? toNumber : event.eventNumber() - 1 + toNumber;
        var back = effectiveAfter(after, actualToNumber);
        var to = back != null ? back.last().to() : Begin;
        step = new Step(event, path, state, to, rolledBack(effective, back));
        effective = back;
      } else {
        var to = path.getLast().toState() != null ? path.getLast().toState() : state;
        step = new Step(event, path, state, to, List.of());
        effective = new Effective(step, effective);
      }
      state = step.to();
      steps.add(step);
      after.put(event.eventNumber(), effective);
    }
    return new Walk(Collections.unmodifiableList(steps), after, effective, state);
  }

  /// The path of transitions an event of the type took from the state, to the transition of the type: the one of the
  /// type, or an alternative of a choice of the type. A rollback without a transition of its own takes the built-in
  /// one, which has no triggers or actions.
  ///
  /// @throws IllegalStateException if there is none
  List<TransitionModel<?, ?>> path(State state, EventType<?, ?> type) {
    var fromState = paths.getOrDefault(state, Map.of());
    var path = fromState.get(type);
    if (path != null)
      return path;
    if (type instanceof Rollback rollbackType)
      return List.of(TransitionModelBuilder.rollbackOn(rollbackType));
    throw new IllegalStateException(String.format(
        "No transition of %s from %s for logged event %s (available: %s)",
        entityType.name(),
        state.name(),
        type.name(),
        fromState.keySet().stream().map(EventType::name).collect(joining(", "))
    ));
  }

  /// The paths from the transition to each of the transitions whose event it may store
  static Stream<List<TransitionModel<?, ?>>> paths(TransitionModel<?, ?> transition) {
    if (transition.filters().isEmpty())
      return Stream.of(List.of(transition));
    return transition.filters().stream()
        .flatMap(filter -> paths(filter.alternative().model()))
        .map(path -> Stream.concat(Stream.of(transition), path.stream()).toList());
  }

  /// The effective steps after the latest event up to the number, or null for none
  private static Effective effectiveAfter(TreeMap<Integer, Effective> after, int eventNumber) {
    var entry = after.floorEntry(eventNumber);
    return entry != null ? entry.getValue() : null;
  }

  /// The steps effective which aren't effective after, latest first
  private static List<Step> rolledBack(Effective effective, Effective after) {
    Set<Step> kept = Collections.newSetFromMap(new IdentityHashMap<>());
    for (var e = after; e != null; e = e.before())
      kept.add(e.last());
    var rolledBack = new ArrayList<Step>();
    for (var e = effective; e != null && !kept.contains(e.last()); e = e.before())
      rolledBack.add(e.last());
    return List.copyOf(rolledBack);
  }
}
