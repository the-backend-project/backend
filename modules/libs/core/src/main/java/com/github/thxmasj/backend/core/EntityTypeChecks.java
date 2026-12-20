package com.github.thxmasj.backend.core;

import static com.github.thxmasj.backend.core.EntityType.Begin;
import static java.util.stream.Collectors.joining;

import com.github.thxmasj.backend.core.internal.EntityTypes;
import com.github.thxmasj.backend.core.internal.EventTypes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/// The checks of the entity types a state machine runs, made when it is created. They fail with the refusals and
/// failures of every entity type at once, each named, so that the entity types are fixed in one go rather than one
/// refusal at a time.
final class EntityTypeChecks {

  private final EntityType entityType;
  private final Map<State, List<TransitionModel<?, ?>>> transitions;
  /// Why the transitions are refused, all of them. Each is told once, by the transition it is declared on, also if the
  /// transition is reached by more than one path.
  private final Set<String> refusals = new LinkedHashSet<>();

  private EntityTypeChecks(EntityType entityType) {
    this.entityType = entityType;
    this.transitions = withoutNullEventTypes(entityType.transitions());
  }

  /// The transitions without those on an event type which is null, e.g. a constant which isn't created yet, which are
  /// refused, so that the other checks, which read the event types, still run on the rest and report their refusals
  private Map<State, List<TransitionModel<?, ?>>> withoutNullEventTypes(Map<State, List<TransitionModel<?, ?>>> all) {
    var checked = new LinkedHashMap<State, List<TransitionModel<?, ?>>>();
    all.forEach((from, fromState) -> {
      var kept = new ArrayList<TransitionModel<?, ?>>();
      for (var transition : fromState) {
        if (EventTypes.eventTypesFor(transition).contains(null))
          refuse("A transition from " + from.name() + " is on an event type which is null, e.g. a constant which isn't " +
              "created yet, or chooses one which is");
        else
          kept.add(transition);
      }
      checked.put(from, kept);
    });
    return checked;
  }

  /// The entity types given, and those their transitions trigger events on, and so on (see
  /// [EntityTypes#resolve(List)]), checked
  ///
  /// @throws IllegalArgumentException with the refusals of the transitions of every entity type, and the failures of
  ///                                  the entity types whose transitions can't be created or checked, e.g. as their
  ///                                  supplier fails, each named, and the event types of an entity type with the same
  ///                                  id. The failures are suppressed exceptions of it, with their stack traces. Also
  ///                                  if one of the entity types given is an [EntityTypeGroup], or if two of the entity
  ///                                  types have the same id.
  /// @throws NullPointerException if one of the entity types given is null, e.g. a constant not created yet
  static List<EntityType> check(List<? extends EntityType> entityTypes) {
    var failures = new LinkedHashMap<EntityType, RuntimeException>();
    List<EntityType> checked = EntityTypes.resolve(entityTypes, failures);
    var refusals = new ArrayList<String>();
    var causes = new ArrayList<RuntimeException>();
    failures.forEach((entityType, e) -> {
      refusals.add("The transitions of entity type " + entityType.name() + " can't be created: " + e);
      causes.add(e);
    });
    refusals.addAll(idAndIndexEventTypesWithTheSameId(checked));
    for (var entityType : checked) {
      try {
        check(entityType);
      } catch (IllegalArgumentException e) {
        refusals.add("The transitions of entity type " + entityType.name() + " are refused: " + e.getMessage());
      } catch (RuntimeException e) {
        refusals.add("The transitions of entity type " + entityType.name() + " can't be checked: " + e);
        causes.add(e);
      }
    }
    if (!refusals.isEmpty()) {
      var e = new IllegalArgumentException(String.join("\n", refusals));
      causes.forEach(e::addSuppressed);
      throw e;
    }
    return checked;
  }

  /// Refuses the entity types which could store anything, for a state machine without a database, which can't store
  /// it: a transition which may store an event, i.e. one of a stored event type on an entity type which is stored, a
  /// delayed or a conditional trigger, which waits in the database, and a trigger on an id or index entity type, whose
  /// events are always stored. The transitions are those of the entity types, the ones they may choose, and their
  /// reversals.
  ///
  /// @param entityTypes the entity types the state machine runs, checked (see [#check(List)])
  /// @throws IllegalArgumentException with the refusals of every entity type, each named
  static void requireStoringNothing(List<EntityType> entityTypes) {
    var refusals = new ArrayList<String>();
    for (var entityType : entityTypes) {
      var checks = new EntityTypeChecks(entityType);
      boolean stored = EntityTypes.stored(entityType);
      for (var fromState : checks.transitions.values())
        for (var transition : fromState)
          checks.requireStoringNothing(transition, stored);
      if (!checks.refusals.isEmpty())
        refusals.add("Entity type " + entityType.name() + " could store, but the state machine has no database: " +
            String.join("; ", checks.refusals));
    }
    if (!refusals.isEmpty())
      throw new IllegalArgumentException(String.join("\n", refusals));
  }

  private void requireStoringNothing(TransitionModel<?, ?> transition, boolean stored) {
    // Only the event of a transition which chooses none is stored
    if (stored && transition.filters().isEmpty() && EventTypes.stored(transition.eventType()))
      refuse("the transition on " + transition.eventType().name() + " stores its event");
    if (!transition.delayedEventTypes().isEmpty())
      refuse("the transition on " + transition.eventType().name() + " has a delayed trigger");
    for (var trigger : transition.triggers()) {
      if (trigger instanceof EventTrigger.Conditional<?, ?, ?>)
        refuse("the transition on " + transition.eventType().name() + " has a conditional trigger");
      if (trigger.entityType() instanceof IdEntityType || trigger.entityType() instanceof IndexEntityType)
        refuse(String.format(
            "the transition on %s triggers %s on the %s entity type %s",
            transition.eventType().name(),
            trigger.eventType().name(),
            trigger.entityType() instanceof IdEntityType ? "id" : "index",
            trigger.entityType().name()
        ));
    }
    if (transition.reverseModel() != null)
      requireStoringNothing(transition.reverseModel(), stored);
    for (var filter : transition.filters())
      requireStoringNothing(filter.alternative().model(), stored);
  }

  /// Refuses each two event types of the entity type, of its transitions or the builtin ones, which have the same id
  /// but are different instances. The ids of event types are unique within an entity type, which its event log and its
  /// transitions tell its event types apart by, but not across entity types: e.g. every outbox request has event types
  /// with the same ids, of its own data types. An event type is made once and shared by the transitions, so the same
  /// event type made twice is refused too, as the two could differ, e.g. in their data types.
  private void requireUniqueEventTypeIds() {
    var byId = new LinkedHashMap<UUID, EventType<?, ?>>();
    var all = new ArrayList<EventType<?, ?>>(BuiltinEventTypes.ALL);
    for (var fromState : transitions.values())
      for (var transition : fromState)
        all.addAll(EventTypes.eventTypesFor(transition));
    // Each instance once, so one made twice is refused once, however many transitions use it
    var seen = Collections.newSetFromMap(new IdentityHashMap<EventType<?, ?>, Boolean>());
    for (var eventType : all) {
      if (!seen.add(eventType))
        continue;
      var other = byId.putIfAbsent(eventType.id(), eventType);
      if (other == null || other == eventType)
        continue;
      if (other.equals(eventType) && other.name().equals(eventType.name()))
        refuse("Event type " + eventType.name() + " with id " + eventType.id() + " is made twice, e.g. by a method " +
            "creating it on each call. Make it once, e.g. as a constant, and use that.");
      else
        refuse("Event types " + other.name() + " and " + eventType.name() + " have the same id " + eventType.id());
    }
  }

  /// A refusal of each two id or index entity types with event types of the same id. The id and index events of all the
  /// id and index entity types are stored together and found by their types alone, e.g. an id by its type and data, so
  /// their ids are unique across those entity types. An entity type whose event types can't be found, e.g. as one of
  /// its transitions is on an event type which is null, is left out, as its own check reports it under its name, and
  /// the others are still compared.
  private static List<String> idAndIndexEventTypesWithTheSameId(List<EntityType> entityTypes) {
    var refusals = new ArrayList<String>();
    var idOrIndexTypes = new LinkedHashMap<UUID, EntityType>();
    for (var entityType : entityTypes) {
      if (!(entityType instanceof IdEntityType) && !(entityType instanceof IndexEntityType))
        continue;
      var byId = new LinkedHashMap<UUID, EventType<?, ?>>();
      try {
        for (var transitions : entityType.transitions().values())
          for (var transition : transitions)
            for (var eventType : EventTypes.eventTypesFor(transition))
              byId.putIfAbsent(eventType.id(), eventType);
      } catch (RuntimeException e) {
        continue;
      }
      byId.forEach((id, eventType) -> {
        var other = idOrIndexTypes.putIfAbsent(id, entityType);
        if (other != null && other != entityType)
          refusals.add(
              "Event type " + eventType.name() + " of " + entityType.name() + " has the id " + id +
                  " of an event type of " + other.name() + ", which the id and index events are told apart by"
          );
      });
    }
    return refusals;
  }

  /// Checks the transitions of the entity type
  ///
  /// @param entityType the entity type whose transitions are checked. Whether its entities are stored (see
  ///              [EntityType.NotStored]) tells whether an event which is not stored may change their state, and its
  ///              id tells a trigger on the entity type from one on another.
  /// @throws IllegalArgumentException with the refusals of the transitions, all of them
  static void check(EntityType entityType) {
    new EntityTypeChecks(entityType).checkTransitions();
  }

  private void checkTransitions() {
    boolean stored = EntityTypes.stored(entityType);
    requireUniqueEventTypeIds();
    transitions.forEach(this::requireUniquePaths);
    requireReachableFromBegin();
    requireLeavingBegin();
    var reachedBySessionOnly = stored ? statesOfEntitiesOfTheSessionOnly() : transitions.keySet();
    var reached = stored ? statesOfStoredEntities() : Set.<State>of();
    var delayingNotStored = notStoredEventTypesWithADelayedTrigger();
    transitions.forEach((from, fromState) -> {
      if (reached.contains(from))
        requireNotStoredToSelf(from, fromState);
      for (var transition : fromState) {
        requireStoredEventOfConditionalTrigger(transition);
        requireDataOfEventTypesWithData(transition);
        requireAtMostOneDelayedTrigger(transition, 0);
        requireNoDelayedTriggerNumberedAlike(transition, 0, List.of(), delayingNotStored);
        if (mayBeOfAnEntityOfTheSessionOnly(reachedBySessionOnly, from, transition)) {
          requireNoLaterTrigger(transition);
          requireNoIdOrIndex(transition);
        }
      }
    });
    if (refusals.size() == 1)
      throw new IllegalArgumentException(refusals.iterator().next());
    if (!refusals.isEmpty())
      throw new IllegalArgumentException(refusals.size() + " refusals of the transitions:\n- " + String.join("\n- ", refusals));
  }

  private void refuse(String refusal) {
    refusals.add(refusal);
  }

  /// Whether the transition may be taken by an entity of the session only: one from a state such an entity reaches, or
  /// one from `Begin` which may choose an event not stored, which creates one
  private boolean mayBeOfAnEntityOfTheSessionOnly(Set<State> reachedBySessionOnly, State from, TransitionModel<?, ?> transition) {
    if (reachedBySessionOnly.contains(from))
      return true;
    return from == Begin && transition.leaves().stream().anyMatch(leaf -> !EventTypes.stored(leaf.eventType()));
  }

  /// A conditional trigger refers to the event of its transition, so the transition, and every transition it may
  /// choose, must be of an event which is stored
  private void requireStoredEventOfConditionalTrigger(TransitionModel<?, ?> transition) {
    if (transition.triggers().stream().anyMatch(trigger -> trigger instanceof EventTrigger.Conditional<?, ?, ?>)) {
      for (var leaf : transition.leaves()) {
        if (!EventTypes.stored(leaf.eventType()))
          refuse(String.format(
              "The transition on %s has a conditional trigger, which refers to its event, but the transition on %s, which " +
                  "it may choose, is not stored",
              transition.eventType().name(),
              leaf.eventType().name()
          ));
      }
    }
    for (var filter : transition.filters())
      requireStoredEventOfConditionalTrigger(filter.alternative().model());
  }

  /// An event of a type with data has data: `output()` without a data adapter, which gives an event without data, is
  /// only for an event type without data, of [DataType#none()]. Otherwise the event is stored without data, which its
  /// readers would have to expect.
  private void requireDataOfEventTypesWithData(TransitionModel<?, ?> transition) {
    for (var leaf : transition.leaves())
      if (leaf.withoutData() && !(leaf.eventType().outputDataType() instanceof DataType.NoneDataType))
        refuse(String.format(
            "The transition on %s has no output, but its event type has data, of %s. Give its output with " +
                "output(dataAdapter), or use an event type without data",
            leaf.eventType().name(),
            leaf.eventType().outputDataType().name()
        ));
  }

  /// An entity has at most one pending delayed trigger, which the next event stored on it replaces, so a transition,
  /// with the one it chooses, can't trigger two delayed events, as the second would replace the first. The refusal is
  /// told by the transition on which the second is declared, and not again by the transitions it may choose.
  private void requireAtMostOneDelayedTrigger(TransitionModel<?, ?> transition, int inherited) {
    int delayed = inherited + transition.delayedEventTypes().size();
    if (delayed > 1) {
      refuse(String.format(
          "The transition on %s triggers %d delayed events%s, but an entity has at most one pending delayed trigger, so " +
              "the second would replace the first",
          transition.eventType().name(),
          delayed,
          inherited > 0 ? ", with the transitions choosing it" : ""
      ));
      return;
    }
    for (var filter : transition.filters())
      requireAtMostOneDelayedTrigger(filter.alternative().model(), delayed);
  }

  /// The event types of transitions of the entity type which may end in an event not stored with a delayed trigger on
  /// the way to it. The event stored, and so the number of the delayed trigger, is that of the transition chosen, not
  /// of the one choosing, so each path from the transition to one it may choose is judged by the one it ends in.
  private Set<EventType<?, ?>> notStoredEventTypesWithADelayedTrigger() {
    var types = new HashSet<EventType<?, ?>>();
    for (var fromState : transitions.values())
      for (var transition : fromState)
        if (endsNotStoredWithADelayedTrigger(transition, false))
          types.add(transition.eventType());
    return types;
  }

  private static boolean endsNotStoredWithADelayedTrigger(TransitionModel<?, ?> transition, boolean delayedBefore) {
    boolean delayed = delayedBefore || !transition.delayedEventTypes().isEmpty();
    if (transition.filters().isEmpty())
      return delayed && !EventTypes.stored(transition.eventType());
    return transition.filters().stream().anyMatch(filter -> endsNotStoredWithADelayedTrigger(filter.alternative().model(), delayed));
  }

  /// A delayed trigger is numbered after the event of its transition if that is stored, and with its number if it
  /// isn't. So a transition with a delayed trigger which triggers, on its own entity, an event not stored whose
  /// transition has a delayed trigger too, would have two delayed triggers on the entity with the same number, of which
  /// only one can be pending. The entity a trigger is on is only known when it is taken, so a trigger on this entity
  /// type of an event not stored with a delayed trigger is taken to be on the same entity, which is refused, as the
  /// transaction would fail when stored. A trigger on another entity type is not. The refusal is told by the transition
  /// the trigger is declared on, once, however many of the paths through it have a delayed trigger.
  private void requireNoDelayedTriggerNumberedAlike(
      TransitionModel<?, ?> transition,
      int inheritedDelayed,
      List<DeclaredTrigger> inheritedTriggers,
      Set<EventType<?, ?>> delayingNotStored
  ) {
    int delayed = inheritedDelayed + transition.delayedEventTypes().size();
    var triggers = new ArrayList<>(inheritedTriggers);
    for (var trigger : transition.triggers())
      triggers.add(new DeclaredTrigger(transition, trigger));
    if (transition.filters().isEmpty()) {
      if (delayed == 0)
        return;
      for (var declared : triggers) {
        var trigger = declared.trigger();
        if (!(trigger instanceof EventTrigger.Conditional<?, ?, ?>) && delayingNotStored.contains(trigger.eventType()) && isOnTheEntityType(trigger))
          refuse(String.format(
              "The transition on %s triggers %s, which isn't stored and has a delayed trigger, and it, or a transition " +
                  "it chooses or is chosen by, has a delayed trigger too. On the same entity, the two would have the " +
                  "same number, but an entity has at most one pending delayed trigger",
              declared.transition().eventType().name(),
              trigger.eventType().name()
          ));
      }
    }
    for (var filter : transition.filters())
      requireNoDelayedTriggerNumberedAlike(filter.alternative().model(), delayed, triggers, delayingNotStored);
  }

  /// A trigger with the transition it is declared on
  private record DeclaredTrigger(TransitionModel<?, ?> transition, EventTrigger<?, ?, ?> trigger) {}

  /// An entity of the session only is never stored, so an id or index event, by which an entity is found later, would
  /// point to an entity which doesn't exist, and an id would be claimed for good. Its transitions, and those they may
  /// choose, therefore can't trigger events on an id or index entity type.
  private void requireNoIdOrIndex(TransitionModel<?, ?> transition) {
    for (var trigger : transition.triggers())
      if (trigger.entityType() instanceof IdEntityType || trigger.entityType() instanceof IndexEntityType)
        refuse(String.format(
            "The transition on %s may be of an entity of the session only, which is never stored, so it can't trigger %s " +
                "on the %s entity type %s, which would point to an entity which doesn't exist",
            transition.eventType().name(),
            trigger.eventType().name(),
            trigger.entityType() instanceof IdEntityType ? "id" : "index",
            trigger.entityType().name()
        ));
    for (var filter : transition.filters())
      requireNoIdOrIndex(filter.alternative().model());
  }

  /// Whether the trigger is on the entity type of the transitions, or may be: on a group which includes it, or without
  /// an entity type of its own, as a delayed trigger, which is on the entity of its transition
  private boolean isOnTheEntityType(EventTrigger<?, ?, ?> trigger) {
    if (trigger.entityType() == null)
      return true;
    return trigger.entityType().id().equals(entityType.id())
        || trigger.entityType() instanceof EntityTypeGroup group && group.includes(entityType);
  }

  /// An entity of the session only is not found after its session, so its transitions, and those they may choose, can't
  /// have delayed or conditional triggers, which fire in a session of their own
  private void requireNoLaterTrigger(TransitionModel<?, ?> transition) {
    boolean conditional = transition.triggers().stream().anyMatch(trigger -> trigger instanceof EventTrigger.Conditional<?, ?, ?>);
    if (conditional || !transition.delayedEventTypes().isEmpty())
      refuse(String.format(
          "The transition on %s may be of an entity of the session only, which is not found after its session, so it " +
              "can't have a %s trigger, which fires in a session of its own",
          transition.eventType().name(),
          conditional ? "conditional" : "delayed"
      ));
    for (var filter : transition.filters())
      requireNoLaterTrigger(filter.alternative().model());
  }

  /// A transition from `Begin` creates the entity, so it must leave `Begin`, as an entity in it couldn't be told from
  /// one which doesn't exist, and its state would be that of an entity without events. An id or index entity has no
  /// states, so all its events are taken from `Begin`.
  private void requireLeavingBegin() {
    if (entityType instanceof IdEntityType || entityType instanceof IndexEntityType)
      return;
    for (var transition : transitions.getOrDefault(Begin, List.of()))
      for (var leaf : transition.leaves())
        if (leaf.toState() == null || leaf.toState() == Begin)
          refuse(String.format(
              "The transition on %s from Begin stays in Begin, but it creates the entity, so it must leave Begin",
              leaf.eventType().name()
          ));
  }

  /// Every entity is created from `Begin`, as its state is found by replaying its events from there, so a state with
  /// transitions which `Begin` doesn't lead to could never be left, and is refused, as is an entity type with
  /// transitions but none from `Begin`
  private void requireReachableFromBegin() {
    if (transitions.values().stream().allMatch(List::isEmpty))
      return;
    if (transitions.getOrDefault(Begin, List.of()).isEmpty()) {
      refuse("The entity type has transitions, but none from Begin, from which every entity is created");
      return;
    }
    var reached = new HashSet<State>();
    var toVisit = new ArrayDeque<State>(List.of(Begin));
    while (!toVisit.isEmpty())
      for (var transition : transitions.getOrDefault(toVisit.removeFirst(), List.of()))
        for (State target : targets(transition))
          if (reached.add(target))
            toVisit.add(target);
    for (var entry : transitions.entrySet())
      if (entry.getKey() != Begin && !entry.getValue().isEmpty() && !reached.contains(entry.getKey()))
        refuse(String.format(
            "State %s is not reached from Begin, from which every entity is created, so its transitions are never taken",
            entry.getKey().name()
        ));
  }

  /// The states the transition may lead to: those of the transitions it may choose, as a transition with choices
  /// always ends in one of them, or its own if it has none
  private List<State> targets(TransitionModel<?, ?> transition) {
    return transition.leaves().stream().map(TransitionModel::toState).filter(Objects::nonNull).toList();
  }

  /// The states an entity which is stored reaches: from `Begin` by the events stored, as one created by an event not
  /// stored is an entity of the session only, and from there by any event. The states only entities of the session
  /// reach may be left by events not stored.
  private Set<State> statesOfStoredEntities() {
    return statesReachedFromBegin(EventTypes::stored);
  }

  /// The states an entity of the session only of a stored entity type reaches: from `Begin` by the events not stored,
  /// which create one, and from there by any event
  private Set<State> statesOfEntitiesOfTheSessionOnly() {
    return statesReachedFromBegin(eventType -> !EventTypes.stored(eventType));
  }

  /// The states reached from the leaves from `Begin` whose event types are of the kind, and from there by any event
  private Set<State> statesReachedFromBegin(Predicate<EventType<?, ?>> kind) {
    var reached = new HashSet<State>();
    var toVisit = new ArrayDeque<State>();
    for (var transition : transitions.getOrDefault(Begin, List.of()))
      for (var leaf : transition.leaves())
        if (kind.test(leaf.eventType()) && leaf.toState() != null && reached.add(leaf.toState()))
          toVisit.add(leaf.toState());
    while (!toVisit.isEmpty()) {
      State state = toVisit.removeFirst();
      for (var transition : transitions.getOrDefault(state, List.of()))
        for (var leaf : transition.leaves())
          if (leaf.toState() != null && reached.add(leaf.toState()))
            toVisit.add(leaf.toState());
    }
    return reached;
  }

  /// An event which is not stored is not in the log, so it must not change the state of an entity which is stored. One
  /// creating an entity, from [EntityType#Begin], makes the entity one of the session only, whose state is not found
  /// from a log.
  private void requireNotStoredToSelf(State from, List<TransitionModel<?, ?>> transitionsFromState) {
    for (var transition : transitionsFromState) {
      for (var leaf : transition.leaves()) {
        if (!EventTypes.stored(leaf.eventType()) && leaf.toState() != null && !leaf.toState().equals(from))
          refuse(String.format(
              "Event type %s is not stored, but its transition from %s goes to %s. The state of an entity is found " +
                  "from its stored events, so a transition on an event which is not stored must stay in its state",
              leaf.eventType().name(),
              from.name(),
              leaf.toState().name()
          ));
      }
    }
  }

  /// Only the event of a chosen transition is stored, so the transition of a logged event is found from the paths from
  /// the state, through the choices, to a transition of its type, of which the first is taken (see [LogWalker]). Paths
  /// from the state to the same event type are refused if they differ in what the state machine finds from the log of
  /// an entity: the target state, to find its current state, the reverse model, to roll the event back, and the delayed
  /// triggers and actions of the path, to find what the event did, e.g. whether an action of it is pending. The log
  /// couldn't tell which of them was taken. Their immediate triggers may differ, e.g. in the transitions before a choice
  /// rejecting a request, as they are taken in the transaction of the event.
  private void requireUniquePaths(State from, List<TransitionModel<?, ?>> transitionsFromState) {
    var byEventType = new HashMap<EventType<?, ?>, List<TransitionModel<?, ?>>>();
    for (var transition : transitionsFromState) {
      for (var path : transition.paths().toList()) {
        var other = byEventType.putIfAbsent(path.getLast().eventType(), path);
        String difference = other != null ? difference(other, path) : null;
        if (difference != null) {
          refuse(String.format(
              "Event type %s has paths from %s with different %s: %s and %s. The event of a chosen transition is " +
                  "stored, so the path of a logged event would be ambiguous. Give the alternatives event types of " +
                  "their own, or share one transition between them.",
              path.getLast().eventType().name(),
              from.name(),
              difference,
              describe(other),
              describe(path)
          ));
        }
      }
    }
  }

  /// What the log would have to tell the paths apart by, or null if nothing. Reverse models are compared by identity,
  /// since separately built ones can't be compared, and actions by their `equals`, which is identity unless an action
  /// defines it.
  private static String difference(List<TransitionModel<?, ?>> a, List<TransitionModel<?, ?>> b) {
    if (!Objects.equals(a.getLast().toState(), b.getLast().toState()))
      return "target states";
    if (a.getLast().reverseModel() != b.getLast().reverseModel())
      return "reverse models";
    if (!a.stream().flatMap(t -> t.delayedEventTypes().stream()).toList().equals(b.stream().flatMap(t -> t.delayedEventTypes().stream()).toList()))
      return "delayed triggers";
    if (!actions(a).equals(actions(b)))
      return "actions";
    return null;
  }

  private static List<Action<?>> actions(List<TransitionModel<?, ?>> path) {
    return path.stream().<Action<?>>flatMap(t -> t.actions().stream()).toList();
  }

  private static String describe(List<TransitionModel<?, ?>> path) {
    return path.stream().map(t -> t.eventType().name()).collect(joining(" -> ", "[", "]"));
  }
}
