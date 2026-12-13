package com.github.thxmasj.backend.http.inbox;

import static com.github.thxmasj.backend.core.EntitySelector.CreationMode.CreateIfNotExists;
import static com.github.thxmasj.backend.core.EntitySelector.entityId;
import static com.github.thxmasj.backend.core.EntitySelector.entityIdFromSession;
import static com.github.thxmasj.backend.core.EntitySelector.idEvent;
import static com.github.thxmasj.backend.core.EntitySelector.newEntity;
import static com.github.thxmasj.backend.core.EntityType.Begin;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static com.github.thxmasj.backend.http.inbox.HttpInbox.BadRequestResponseCreated;
import static com.github.thxmasj.backend.http.inbox.HttpInbox.RequestReceived;
import static com.github.thxmasj.backend.http.inbox.HttpInbox.RequestRejectedAsUnroutable;
import static com.github.thxmasj.backend.http.inbox.HttpInbox.RequestRouted;
import static com.github.thxmasj.backend.http.inbox.HttpInbox.ResponseCreated;
import static com.github.thxmasj.backend.http.inbox.HttpInbox.RollbackRequestReceived;
import static com.github.thxmasj.backend.http.inbox.RequestRoutingType.RequestRouting;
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
import com.github.thxmasj.backend.core.EventReference;
import com.github.thxmasj.backend.core.EventTrigger;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.GuardedTransition;
import com.github.thxmasj.backend.core.State;
import com.github.thxmasj.backend.core.TransitionModel;
import com.github.thxmasj.backend.core.Tuples.Tuple2;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpResponse;
import com.github.thxmasj.backend.http.inbox.HttpInboxRequest.Process;
import com.github.thxmasj.backend.transport.inbox.Checks;
import com.github.thxmasj.backend.transport.inbox.Validator;
import jakarta.annotation.Nullable;
import java.time.ZonedDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/// The transitions of `RequestRouting`, and the check of the responses of the inbox requests. The transitions of the
/// inbox requests are those of the transport inbox (see `InboxTransitions`).
interface TransitionModels {

  static Map<State, List<TransitionModel<?, ?>>> requestRoutingTransitions(List<HttpInboxRequest<?>> requests) {
    var routes = new ArrayList<GuardedTransition<HttpRequest<byte[]>, HttpRequest<byte[]>, ?>>();
    for (HttpInboxRequest<?> request : requests) {
      routes.add(new GuardedTransition<>(request::matches, routedTo(request, false), d -> d));
      if (request.rollback() != null)
        routes.add(new GuardedTransition<>(request::matchesRollback, routedTo(request, true), d -> d));
    }
    return Map.of(
        Begin, List.of(
            onEvent(RequestReceived).to(Routed)
                .assembleInput()
                .choice(routes)
                .otherwise(
                    onEvent(RequestRejectedAsUnroutable).to(Rejected)
                        .assembleInput()
                        .trigger(BadRequestResponseCreated).with(d -> d).on(RequestRouting).identifiedBy(entityIdFromSession())
                        .output(),
                    _ -> "No route matching request"
                )
        ),
        Routed, List.of(
            onEvent(ResponseCreated).to(Completed)
                .assembleInput()
                .output(d -> d)
        ),
        Rejected, List.of(
            onEvent(BadRequestResponseCreated).to(Completed)
                .assemble(c -> c)
                .output(d -> badRequest(d.input(), d.correlationId(), d.timestamp()))
        ),
        Completed, List.of()
    );
  }

  /// Routes a request to a new entity of the inbox request, or a rollback to the entity of the request it rolls back
  private static <T> TransitionModel<HttpRequest<byte[]>, HttpRequest<byte[]>> routedTo(HttpInboxRequest<T> request, boolean rollback) {
    return onEvent(RequestRouted).to(Routed)
        .assembleInput()
        .trigger(rollback ? RollbackRequestReceived : RequestReceived).with(d -> d).on(request)
        .identifiedBy(d -> rollback ? rollbackSelector(request, d) : newEntity())
        .output(Tuple2::t1);
  }

  /// The entity of the request with the message id of the rollback, which is created if there is none, or a new entity
  /// to reject the rollback if it is invalid
  private static <T> EntitySelector rollbackSelector(HttpInboxRequest<T> request, HttpRequest<byte[]> message) {
    var validation = Validator.validateRollback(request.rollback().checks(), message);
    return validation.routedRequest() != null ?
        idEvent(MessageIdClaimed, validation.routedRequest().messageId(), CreateIfNotExists) :
        newEntity();
  }

  /// Checks that every inbox request takes the responses its own processes may give. From the event of a process on
  /// its entity type, the transitions taken on that event in any state are followed, with all the transitions they may
  /// choose, as which one is taken is decided at runtime. The event types they trigger on the group of inbox requests
  /// are the responses given. The events they trigger at once on other entities, which are calculated in the same
  /// session, are followed in the same way. Delayed and conditional triggers, and actions such as sending an outbox
  /// request, are not followed, as what they lead to is calculated later, so a response given that way is checked when
  /// it is given.
  static void checkResponses(List<HttpInboxRequest<?>> requests) {
    for (HttpInboxRequest<?> request : requests) {
      Set<UUID> taken = request.transitions().get(Dispatched).stream()
          .map(transition -> transition.eventType().id())
          .collect(toSet());
      for (Process<?, ?> process : request.processes()) {
        for (var given : responsesGiven(new Event(process.entityType(), process.eventType()), request)) {
          if (!taken.contains(given.response().id()))
            throw new IllegalArgumentException(String.format(
                "The inbox request %s doesn't take the response %s, which %s on %s triggers on %s, on the way from " +
                    "its process %s on %s. Add it to the request with .response(..)",
                request.name(),
                given.response().name(),
                given.by().eventType().name(),
                given.by().entityType().name(),
                HttpInbox.Request.name(),
                process.eventType().name(),
                process.entityType().name()
            ));
        }
      }
    }
  }

  /// An event type on an entity type
  record Event(EntityType entityType, EventType<?, ?> eventType) {

    UUID id() {
      return eventType.id();
    }

  }

  /// A response triggered on the group of inbox requests by a transition taken on the event
  record Given(Event by, EventType<?, ?> response) {}

  /// The responses triggered on the request by the transitions taken on the event, and on the events they trigger at
  /// once, except on the inbox's own entity types
  private static List<Given> responsesGiven(
      Event start,
      HttpInboxRequest<?> request
  ) {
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
            given.add(new Given(event, triggered));
          else if (!(target instanceof EntityTypeGroup) && !isInboxEntityType(target))
            toVisit.addLast(new Event(target, triggered));
        }
      }
    }
    return given;
  }

  private static boolean isInboxEntityType(EntityType entityType) {
    return entityType instanceof HttpInboxRequest<?> || RequestRouting.includes(entityType) || entityType.equals(MessageIds) || entityType.equals(Index);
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

  private static HttpResponse<byte[]> badRequest(String detail, String correlationId, ZonedDateTime timestamp) {
    return createResponseMessage(new BadRequest(), null, correlationId, timestamp, detail);
  }

  private static HttpResponse<byte[]> createResponseMessage(
      HttpResponseCreator responseCreator,
      @Nullable EventReference eventReference,
      String correlationId,
      ZonedDateTime timestamp,
      String data
  ) {
    return responseCreator.create(
        data,
        eventReference != null ? eventReference.entityId() : null,
        timestamp,
        correlationId
    );
  }
}
