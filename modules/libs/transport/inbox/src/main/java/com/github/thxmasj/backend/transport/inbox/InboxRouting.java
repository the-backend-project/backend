package com.github.thxmasj.backend.transport.inbox;

import static com.github.thxmasj.backend.core.EntitySelector.CreationMode.CreateIfNotExists;
import static com.github.thxmasj.backend.core.EntitySelector.entityIdFromSession;
import static com.github.thxmasj.backend.core.EntitySelector.idEvent;
import static com.github.thxmasj.backend.core.EntitySelector.newEntity;
import static com.github.thxmasj.backend.core.EntityType.Begin;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static com.github.thxmasj.backend.transport.inbox.InboxIndex.Index;
import static com.github.thxmasj.backend.transport.inbox.InboxMessageIds.MessageIdClaimed;
import static com.github.thxmasj.backend.transport.inbox.InboxMessageIds.MessageIds;
import static com.github.thxmasj.backend.transport.inbox.InboxState.Completed;
import static com.github.thxmasj.backend.transport.inbox.InboxState.Dispatched;
import static com.github.thxmasj.backend.transport.inbox.InboxState.Rejected;
import static com.github.thxmasj.backend.transport.inbox.InboxState.Routed;
import static java.util.stream.Collectors.toSet;

import com.github.thxmasj.backend.core.EntitySelector;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EntityTypeGroup;
import com.github.thxmasj.backend.core.EventTrigger;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.GuardedTransition;
import com.github.thxmasj.backend.core.State;
import com.github.thxmasj.backend.core.TransitionModel;
import com.github.thxmasj.backend.core.Tuples.Tuple2;
import com.github.thxmasj.backend.core.internal.Memoized;
import com.github.thxmasj.backend.transport.inbox.Replies.Kind;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/// The `RequestRouting` entity type of an inbox, routing each message it receives to the inbox request matching it,
/// and giving the transport the reply of the inbox request. A message matching none is rejected as unroutable, with
/// a reply of the kind [Kind#Invalid]. Its entities are not stored, but are of the session of the message only (see
/// [EntityType.NotStored]): the inbox requests store the messages and replies. Each inbox's routing has a name and id of
/// its own, given by its transport, so that the inboxes of several transports run in one state machine. The routings of
/// all inboxes are in the same group, which the inbox requests give their replies to.
///
/// @param <M> the message
/// @param <R> the reply
/// @param <F> the refusal of an unauthorized message
public final class InboxRouting<M, R, F> implements EntityType.NotStored {

  /// The routing of any inbox, which an inbox request gives its reply by triggering
  /// [InboxEventTypes#responseCreated()] on, identified by the session
  static final EntityTypeGroup Group = EntityTypeGroup.of(
      "RequestRouting",
      UUID.fromString("7c2e9a41-5d8b-4f36-b0e7-1a4c6f8d2b95"),
      entityType -> entityType instanceof InboxRouting<?, ?, ?>
  );

  private final String name;
  private final UUID id;
  private final List<RequestDefinition<M, R, F, ?>> requests;
  private final InboxTransport<M, R, F> transport;
  private final Memoized<Map<State, List<TransitionModel<?, ?>>>> transitions;

  /// The routing to the inbox requests, in the order their matchers are tried. The inbox requests' transitions are
  /// asked for only when the routing's are, so that the inbox may be created before what they refer to.
  ///
  /// @param name the name of the routing, e.g. `RequestRouting` for HTTP
  /// @param id the id of the routing, which differs from those of the other inboxes' routings
  public InboxRouting(String name, UUID id, List<RequestDefinition<M, R, F, ?>> requests, InboxTransport<M, R, F> transport) {
    this.name = Objects.requireNonNull(name, "name");
    this.id = Objects.requireNonNull(id, "id");
    this.requests = List.copyOf(requests);
    this.transport = Objects.requireNonNull(transport, "transport");
    this.transitions = new Memoized<>(this::routingTransitions, "transitions of " + name);
  }

  @Override
  public String name() {
    return name;
  }

  @Override
  public UUID id() {
    return id;
  }

  @Override
  public Map<State, List<TransitionModel<?, ?>>> transitions() {
    return transitions.get();
  }

  @Override
  public String toString() {
    return name();
  }

  private Map<State, List<TransitionModel<?, ?>>> routingTransitions() {
    var eventTypes = transport.eventTypes();
    var routes = new ArrayList<GuardedTransition<M, M, ?>>();
    for (var request : requests) {
      routes.add(new GuardedTransition<>(request.matcher(), routedTo(request, null), d -> d));
      if (request.rollback() != null)
        routes.add(new GuardedTransition<>(request.rollback().matcher(), routedTo(request, request.rollback()), d -> d));
    }
    return Map.of(
        Begin, List.of(
            onEvent(eventTypes.requestReceived()).to(Routed)
                .assembleInput()
                .choice(routes)
                .otherwise(
                    onEvent(eventTypes.requestRejectedAsUnroutable()).to(Rejected)
                        .assembleInput()
                        .trigger(eventTypes.badRequestResponseCreated()).with(d -> d).on(Group).identifiedBy(entityIdFromSession())
                        .output(),
                    _ -> "No route matching request"
                )
        ),
        Routed, List.of(
            onEvent(eventTypes.responseCreated()).to(Completed)
                .assembleInput()
                .output(d -> d)
        ),
        Rejected, List.of(
            onEvent(eventTypes.badRequestResponseCreated()).to(Completed)
                .assemble(c -> c)
                .output(d -> transport.replies().reply(Kind.Invalid, d.input(), null, d.correlationId(), d.timestamp()))
        ),
        Completed, List.of()
    );
  }

  /// Routes a message to a new entity of the inbox request, or a rollback to the entity of the request it rolls back
  private TransitionModel<M, M> routedTo(RequestDefinition<M, R, F, ?> request, InboxRollback<M, F> rollback) {
    var eventTypes = transport.eventTypes();
    return onEvent(eventTypes.requestRouted()).to(Routed)
        .assembleInput()
        .trigger(rollback != null ? eventTypes.rollbackRequestReceived() : eventTypes.requestReceived()).with(d -> d)
        .on(request.entityType())
        .identifiedBy(d -> rollback != null ? rollbackSelector(rollback, d) : newEntity())
        .output(Tuple2::t1);
  }

  /// The entity of the request with the message id of the rollback, which is created if there is none, or a new entity
  /// to reject the rollback if it is invalid
  private static <M, F> EntitySelector rollbackSelector(InboxRollback<M, F> rollback, M message) {
    var validation = Validator.validateRollback(rollback.checks(), message);
    return validation.routedRequest() != null ?
        idEvent(MessageIdClaimed, validation.routedRequest().messageId(), CreateIfNotExists) :
        newEntity();
  }

  /// Checks that every inbox request takes the replies its own processes may give. From the event of a process on its
  /// entity type, the transitions taken on that event in any state are followed, with all the transitions they may
  /// choose, as which one is taken is decided at runtime. The event types they trigger on a group including the inbox
  /// request are the replies given. The events they trigger at once on other entities, which are calculated in the
  /// same session, are followed in the same way. Delayed and conditional triggers, and actions such as sending an
  /// outbox request, are not followed, as what they lead to is calculated later, so a reply given that way is checked
  /// when it is given.
  ///
  /// @throws IllegalArgumentException if an inbox request doesn't take a reply its processes may give
  public void checkReplies() {
    for (var request : requests) {
      Set<UUID> taken = request.entityType().transitions().get(Dispatched).stream()
          .map(transition -> transition.eventType().id())
          .collect(toSet());
      for (var process : request.processes()) {
        for (var given : repliesGiven(new Event(process.entityType(), process.eventType()), request.entityType())) {
          if (!taken.contains(given.reply().id()))
            throw new IllegalArgumentException(String.format(
                "The inbox request %s doesn't take the reply %s, which %s on %s triggers on %s, on the way from " +
                    "its process %s on %s. %s",
                request.entityType().name(),
                given.reply().name(),
                given.by().eventType().name(),
                given.by().entityType().name(),
                given.on().name(),
                process.eventType().name(),
                process.entityType().name(),
                transport.missingReplyHint()
            ));
        }
      }
    }
  }

  /// An event type on an entity type
  private record Event(EntityType entityType, EventType<?, ?> eventType) {

    UUID id() {
      return eventType.id();
    }

  }

  /// A reply triggered on a group including the inbox request by a transition taken on the event
  private record Given(Event by, EntityTypeGroup on, EventType<?, ?> reply) {}

  /// The replies triggered on the inbox request by the transitions taken on the event, and on the events they trigger
  /// at once, except on the entity types of an inbox
  private List<Given> repliesGiven(Event start, EntityType request) {
    var given = new ArrayList<Given>();
    var visited = new HashSet<List<UUID>>();
    var toVisit = new ArrayDeque<Event>(List.of(start));
    while (!toVisit.isEmpty()) {
      Event event = toVisit.removeFirst();
      if (!visited.add(List.of(event.entityType().id(), event.id())) || event.entityType() instanceof EntityTypeGroup)
        continue;
      var taken = event.entityType().transitions().values().stream()
          .flatMap(List::stream)
          .filter(transition -> transition.eventType().id().equals(event.id()))
          .toList();
      for (var transition : taken) {
        for (var trigger : immediateTriggers(transition)) {
          EntityType target = trigger.entityType() != null ? trigger.entityType() : event.entityType();
          EventType<?, ?> triggered = trigger.eventType();
          if (target instanceof EntityTypeGroup group && group.includes(request))
            given.add(new Given(event, group, triggered));
          else if (!(target instanceof EntityTypeGroup) && !isInboxEntityType(target))
            toVisit.addLast(new Event(target, triggered));
        }
      }
    }
    return given;
  }

  /// Whether the entity type is of an inbox, this one or another: a routing, the message ids, the index or an inbox
  /// request, whose replies are its own
  private boolean isInboxEntityType(EntityType entityType) {
    return entityType instanceof InboxRequest ||
        Group.includes(entityType) ||
        entityType.equals(MessageIds) ||
        entityType.equals(Index) ||
        requests.stream().anyMatch(request -> request.entityType().equals(entityType));
  }

  /// The triggers of the transition and of the transitions it may choose, which trigger their events at once. A
  /// conditional trigger waits for its condition, and a delayed one isn't among the triggers. The triggers of a
  /// reversal are left out, as it is taken on a later rollback.
  private static List<EventTrigger<?, ?, ?>> immediateTriggers(TransitionModel<?, ?> transition) {
    var triggers = new ArrayList<EventTrigger<?, ?, ?>>();
    for (var trigger : transition.triggers()) {
      if (!(trigger instanceof EventTrigger.Conditional<?, ?, ?>))
        triggers.add(trigger);
    }
    for (var filter : transition.filters())
      triggers.addAll(immediateTriggers(filter.alternative().model()));
    return triggers;
  }
}
