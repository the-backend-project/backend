package com.github.thxmasj.backend.core;

import static com.github.thxmasj.backend.core.EntityType.Begin;
import static java.util.stream.Collectors.joining;

import com.github.thxmasj.backend.core.EventType.Rollback;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/// The steps of the event logs of an entity type through its transitions, found in one place for the state machine,
/// which needs the current state of an entity and the transitions of its events, and for [Replay], which draws them.
///
/// An event doesn't record what caused it, so the transition each event took is found from the state the events before
/// it took the entity to. A transition with choices stores the event of the alternative it chose, so the transition of
/// an event is the path from the transition of the state to that alternative, whose triggers and actions are all those
/// of the event. Several paths from a state may store the same event type, e.g. the same rejection in several choices,
/// but [EntityTypeChecks] refuses those which differ in their target states, reverse models, delayed triggers or
/// actions, so the first of them is taken. Their immediate triggers may differ, so those of the path taken may not be
/// the ones the event's transition triggered.
///
/// A rollback to event number `n` rolls back the events effective before it with a number after `n`, as
/// [EventLog#effectiveEvents()] does, and takes the entity back to its state after the last event it keeps. The state
/// of an entity is found from the effective events alone, so an event rolled back needs no transition, e.g. one which
/// the current version of the application doesn't have.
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
        transition.paths().forEach(path -> byEventType.putIfAbsent(path.getLast().eventType(), path));
      paths.put(state, byEventType);
    });
  }

  /// What a walk over all the events of a log tells of each of them
  @FunctionalInterface
  interface Visitor {

    /// @param path       the transitions the event took, from the transition of the state it was in to the one of the
    ///                   event, which is the last
    /// @param rolledBack for a rollback, the numbers of the events it rolled back, latest first, and otherwise none
    void visit(Event<?> event, List<TransitionModel<?, ?>> path, List<Integer> rolledBack);
  }

  /// An event of a log, with the path of transitions it took, the state of the entity after it, and for a rollback the
  /// steps it rolled back, latest first
  private record Step(Event<?> event, List<TransitionModel<?, ?>> path, State to, List<Step> rolledBack) {

    TransitionModel<?, ?> transition() {
      return path.getLast();
    }

    int number() {
      return event.eventNumber();
    }
  }

  /// The state the effective events of the log took the entity to, or `Begin` if there are none
  ///
  /// @throws IllegalStateException if an effective event has no transition from the state the effective events before
  ///                               it took the entity to, e.g. one of another version of the application
  State state(EventLog log) {
    return state(effective(log));
  }

  /// The transitions the event with the number took, from the transition of the state it was in to its own, which is
  /// the last, or empty if the log has no such event. An effective event's is found from the effective events alone,
  /// a rolled back event's or a rollback's from all the events before it.
  ///
  /// @throws IllegalStateException if an event it is found from has no transition from the state the events before it
  ///                               took the entity to
  Optional<List<TransitionModel<?, ?>>> path(EventLog log, int eventNumber) {
    for (Step step : effective(log))
      if (step.number() == eventNumber)
        return Optional.of(step.path());
    for (Step step : all(log))
      if (step.number() == eventNumber)
        return Optional.of(step.path());
    return Optional.empty();
  }

  /// The reverse models a rollback to the event number runs: those of the transitions of the effective events after
  /// it which have one, latest first
  List<Traverser.Reversal> reversals(EventLog log, int toNumber) {
    return rollingBack(effective(log), toNumber).stream()
        .filter(step -> step.transition().reverseModel() != null)
        .map(step -> new Traverser.Reversal(step.number(), step.transition().reverseModel()))
        .toList();
  }

  /// Visits all the events of the log in order, rolled back ones and rollbacks included, e.g. for drawing them
  ///
  /// @throws IllegalStateException if an event of the log, rolled back or not, has no transition from the state the
  ///                               events before it took the entity to, e.g. one of another version of the application
  void walk(EventLog log, Visitor visitor) {
    for (Step step : all(log))
      visitor.visit(step.event(), step.path(), step.rolledBack().stream().map(Step::number).toList());
  }

  /// The steps of the effective events of the log, those of [EventLog#effectiveEvents()], in order, each taken from the
  /// state the effective events before it took the entity to. The events rolled back, and the rollbacks, aren't
  /// walked, so they need no transitions.
  private List<Step> effective(EventLog log) {
    var steps = new ArrayList<Step>();
    State state = Begin;
    for (Event<?> event : log.effectiveEvents()) {
      var step = step(event, state);
      steps.add(step);
      state = step.to();
    }
    return steps;
  }

  /// The steps of all the events of the log, rolled back ones and rollbacks included, a rollback taking the entity to
  /// its state after the last effective event it keeps
  private List<Step> all(EventLog log) {
    var steps = new ArrayList<Step>(log.events().size());
    var effective = new ArrayList<Step>();
    State state = Begin;
    for (Event<?> event : log.events()) {
      Step step;
      if (event.type() instanceof Rollback rollbackType) {
        var rolledBack = rollingBack(effective, EventLog.rollbackTarget(event, rollbackType));
        // The steps rolled back are the latest effective ones, as the effective steps are in the order of their numbers
        effective.subList(effective.size() - rolledBack.size(), effective.size()).clear();
        step = new Step(event, path(state, event.type()), state(effective), rolledBack);
      } else {
        step = step(event, state);
        effective.add(step);
      }
      steps.add(step);
      state = step.to();
    }
    return steps;
  }

  private static State state(List<Step> steps) {
    return steps.isEmpty() ? Begin : steps.getLast().to();
  }

  /// The steps a rollback to the event number rolls back of the effective ones: those after it, latest first
  private static List<Step> rollingBack(List<Step> effective, int toNumber) {
    return effective.reversed().stream().filter(step -> step.number() > toNumber).toList();
  }

  /// The step of an event which isn't a rollback, from the state
  private Step step(Event<?> event, State from) {
    var path = path(from, event.type());
    var to = path.getLast().toState() != null ? path.getLast().toState() : from;
    return new Step(event, path, to, List.of());
  }

  /// The path of transitions an event of the type took from the state, to the transition of the type: the one of the
  /// type, or an alternative of a choice of the type. A rollback without a transition of its own takes the built-in
  /// one, which has no triggers or actions.
  ///
  /// @throws IllegalStateException if there is none
  private List<TransitionModel<?, ?>> path(State state, EventType<?, ?> type) {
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
}
