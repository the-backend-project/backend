package com.github.thxmasj.backend.http.inbox;

import com.github.thxmasj.backend.core.Action;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EntityTypeGroup;
import com.github.thxmasj.backend.core.EventTrigger;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.StateMachine;
import com.github.thxmasj.backend.core.TransitionModel;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpResponse;
import com.github.thxmasj.backend.http.inbox.HttpServer.Filter;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import reactor.core.publisher.Mono;
import reactor.util.context.ContextView;

/// What every [HttpServer] does with a request it has received, whatever it receives requests with: passes it through
/// the filters to the inbox of the state machine, and answers it within the response timeout
final class InboxExchange {

  /// The key in the Reactor context of the [System#nanoTime()] at which the response timeout of a request passes
  private static final String RESPONSE_DEADLINE = "ResponseDeadline";
  /// The longest response timeout, which a longer one, e.g. one given for no timeout, is taken as, so that it can be
  /// told in nanoseconds, as timers and [System#nanoTime()] need
  private static final Duration MAX_RESPONSE_TIMEOUT = Duration.ofDays(365L * 100);

  private final StateMachine stateMachine;
  private final HttpInbox inbox;
  private final Duration responseTimeout;
  private final List<Filter> filters;
  /// The filters in front of the inbox, built once, as the filters don't change
  private final Function<HttpRequest<byte[]>, Mono<HttpResponse<byte[]>>> chain;

  /// @throws NullPointerException if the response timeout is null
  /// @throws IllegalArgumentException if the response timeout is negative, the state machine doesn't run the request
  ///                                  routing of the inbox, or an entity type which isn't stored has an action, taken
  ///                                  in the session of a request, which may take as long as the response timeout
  InboxExchange(StateMachine stateMachine, HttpInbox inbox, Duration responseTimeout) {
    this(stateMachine, inbox, responseTimeout, List.of());
  }

  private InboxExchange(StateMachine stateMachine, HttpInbox inbox, Duration responseTimeout, List<Filter> filters) {
    if (!stateMachine.runs(inbox.requestRouting()))
      throw new IllegalArgumentException(
          "The state machine doesn't run the request routing of the inbox. Create it with the entity types of the same " +
          "inbox the server is given."
      );
    Objects.requireNonNull(responseTimeout, "responseTimeout");
    if (responseTimeout.isNegative())
      throw new IllegalArgumentException("The response timeout " + responseTimeout + " is negative");
    this.stateMachine = stateMachine;
    this.inbox = inbox;
    this.responseTimeout = responseTimeout.compareTo(MAX_RESPONSE_TIMEOUT) < 0 ? responseTimeout : MAX_RESPONSE_TIMEOUT;
    requireActionsWithinResponseTimeout(inbox, this.responseTimeout);
    this.filters = List.copyOf(filters);
    Function<HttpRequest<byte[]>, Mono<HttpResponse<byte[]>>> chain = this::exchange;
    for (Filter filter : this.filters.reversed()) {
      Function<HttpRequest<byte[]>, Mono<HttpResponse<byte[]>>> next = chain;
      chain = r -> filter.filter(r, next);
    }
    this.chain = chain;
  }

  /// Refuses an action of an entity type which isn't stored, e.g. an outbox request which isn't stored, that is taken
  /// in the session of a request and may take as long as the response timeout. Its outcome comes in the session of the
  /// request, so it must come before the response timeout passes, or the request is answered with 504 Gateway Timeout
  /// before the application can answer it better, e.g. with 502 Bad Gateway.
  ///
  /// The session is followed from the event triggered on the request routing: the transitions taken on an event, with
  /// all the transitions they may choose, and the events they trigger at once, on a group on the types it includes.
  /// Delayed and conditional triggers fire in sessions of their own, so they are not followed. An event triggered on
  /// another entity may find it in any state, and one triggered on the same entity finds it in the state the
  /// transition leads to. The outcome of an action is processed in the session, in the state the transition taking the
  /// action leads to, so the transitions of that state are followed, as its outcomes are only known when it runs.
  private static void requireActionsWithinResponseTimeout(HttpInbox inbox, Duration responseTimeout) {
    // The entity types a group triggered on stands for
    List<EntityType> reachable = EntityType.reachable(inbox.entityTypes());
    var visited = new HashSet<Visit>();
    var toVisit = new ArrayDeque<SessionEvent>();
    toVisit.add(new SessionEvent(inbox.requestRouting(), null, inbox.trigger().eventType()));
    while (!toVisit.isEmpty()) {
      SessionEvent event = toVisit.removeFirst();
      if (event.entityType() instanceof EntityTypeGroup group) {
        for (EntityType included : reachable)
          if (group.includes(included))
            toVisit.addLast(new SessionEvent(included, event.state(), event.eventType()));
        continue;
      }
      if (!visited.add(new Visit(event.entityType().id(), event.state(), event.eventType().id())))
        continue;
      for (var entry : event.entityType().transitions().entrySet()) {
        if (event.state() != null && !entry.getKey().name().equals(event.state()))
          continue;
        for (TransitionModel<?, ?> transition : entry.getValue())
          if (transition.eventType().id().equals(event.eventType().id()))
            follow(transition, entry.getKey().name(), List.of(), List.of(), event.entityType(), responseTimeout, toVisit);
      }
    }
  }

  /// Follows the transition from the state to each transition it may choose, gathering the actions and the triggers
  /// which fire at once on the way, and the session from the state each of them leads to. A conditional trigger waits for its
  /// condition, and a delayed one isn't among the triggers. The triggers of a reversal are left out, as it is taken on
  /// a later rollback.
  private static void follow(
      TransitionModel<?, ?> transition,
      String from,
      List<Action<?>> actionsBefore,
      List<EventTrigger<?, ?, ?>> triggersBefore,
      EntityType entityType,
      Duration responseTimeout,
      ArrayDeque<SessionEvent> toVisit
  ) {
    List<Action<?>> actions = new ArrayList<>(actionsBefore);
    actions.addAll(transition.actions());
    List<EventTrigger<?, ?, ?>> triggers = new ArrayList<>(triggersBefore);
    for (var trigger : transition.triggers())
      if (!(trigger instanceof EventTrigger.Conditional<?, ?, ?>))
        triggers.add(trigger);
    if (!transition.filters().isEmpty()) {
      for (var filter : transition.filters())
        follow(filter.alternative().model(), from, actions, triggers, entityType, responseTimeout, toVisit);
      return;
    }
    // A transition to itself has no state to go to
    String state = transition.toState() != null ? transition.toState().name() : from;
    for (Action<?> action : actions) {
      if (entityType instanceof EntityType.NotStored && action.timeout().compareTo(responseTimeout) >= 0)
        throw new IllegalArgumentException(
            "The action " + action.name() + " of " + entityType.name() + ", which isn't stored, is taken " +
            "in the session of a request with the timeout " + action.timeout() + ", which isn't shorter than " +
            "the response timeout " + responseTimeout + ", so the request would be answered with 504 Gateway " +
            "Timeout before its outcome comes. Give it a shorter timeout, e.g. the inflight timeout of an outbox " +
            "request, or a longer response timeout."
        );
      // Its outcome, an event on the same entity, is processed in the session, in the state the transition leads to
      entityType.transitions().entrySet().stream()
          .filter(entry -> entry.getKey().name().equals(state))
          .flatMap(entry -> entry.getValue().stream())
          .forEach(outcome -> toVisit.addLast(new SessionEvent(entityType, state, outcome.eventType())));
    }
    for (EventTrigger<?, ?, ?> trigger : triggers)
      toVisit.addLast(trigger.entityType() != null
          ? new SessionEvent(trigger.entityType(), null, trigger.eventType())
          : new SessionEvent(entityType, state, trigger.eventType()));
  }

  /// An event type triggered on an entity type in the session of a request, finding it in the named state, or in any
  /// state if it is null
  private record SessionEvent(EntityType entityType, String state, EventType<?, ?> eventType) {}

  /// An event of the session followed already
  private record Visit(UUID entityTypeId, String state, UUID eventTypeId) {}

  /// @throws NullPointerException if the filter is null
  InboxExchange filter(Filter filter) {
    Objects.requireNonNull(filter, "filter");
    List<Filter> filters = new ArrayList<>(this.filters);
    filters.add(filter);
    return new InboxExchange(stateMachine, inbox, responseTimeout, filters);
  }

  /// The response to a request, of 504 Gateway Timeout if the response timeout passes first, counted from the
  /// subscription, and of 500 Internal Server Error if the request fails or a filter gives no response
  ///
  /// @param request the request as it is received, which the response timeout covers, e.g. the reading of its body
  Mono<HttpResponse<byte[]>> respond(Mono<HttpRequest<byte[]>> request) {
    return request.flatMap(chain)
        .switchIfEmpty(Mono.error(() -> new IllegalStateException("No response from the filters")))
        .timeout(responseTimeout)
        // When the timeout passes, taken as the timeout starts, so that the state machine is given the time left after
        // the body is read and the filters have run
        .contextWrite(ctx -> ctx.put(RESPONSE_DEADLINE, System.nanoTime() + responseTimeout.toNanos()))
        .onErrorResume(TimeoutException.class, _ -> Mono.just(new HttpResponse<>(504, "Gateway Timeout")))
        .onErrorResume(_ -> Mono.just(new HttpResponse<>(500, "Internal Server Error")));
  }

  private Mono<HttpResponse<byte[]>> exchange(HttpRequest<byte[]> requestMessage) {
    return Mono.deferContextual(ctx -> stateMachine.onEvent(inbox.trigger(), requestMessage, timeLeft(ctx))
        // First event is the triggered event, second is the response event
        .skip(1)
        .next()
        // The response as given, which the event log may have masked
        .map(event -> HttpResponse.raw(event.getUnmarshalledData()))
        .switchIfEmpty(Mono.error(
            () -> new IllegalStateException("No response event for " + requestMessage.requestLine())
        )));
  }

  /// The time left of the response timeout of the request
  private Duration timeLeft(ContextView ctx) {
    Long deadline = ctx.getOrDefault(RESPONSE_DEADLINE, null);
    return deadline == null ? responseTimeout : Duration.ofNanos(Math.max(0, deadline - System.nanoTime()));
  }

}
