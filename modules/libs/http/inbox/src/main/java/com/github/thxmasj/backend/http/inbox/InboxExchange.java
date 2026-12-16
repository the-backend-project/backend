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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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
  /// in the session of a request and may not give its outcome before the response timeout passes. Its outcome comes in
  /// the session of the request, so it must come before then, or the request is answered with 504 Gateway Timeout
  /// before the application can answer it better, e.g. with 502 Bad Gateway. The outcome may come as late as the
  /// action's timeout, counted from when the outcomes of the actions before it in the session came, as late as their
  /// timeouts too.
  ///
  /// The session is followed from the event triggered on the request routing: the transitions taken on an event, with
  /// all the transitions they may choose, the events they trigger at once, on a group on the types it includes, and
  /// the outcomes of their actions. Delayed and conditional triggers fire in sessions of their own, so they are not
  /// followed. An event triggered at once may find its entity in any state, as which entity of the type it is triggered
  /// on isn't known without the data. The outcome of an action isn't declared, so it is taken to be a transition on an
  /// event which no transition triggers at once, conditionally or when reversed, as `Replay` does, from the state the
  /// transition taking the action leads to, or from one its entity may be taken to from there by events triggered at
  /// once in the meantime.
  private static void requireActionsWithinResponseTimeout(HttpInbox inbox, Duration responseTimeout) {
    // The entity types a group triggered on stands for
    List<EntityType> reachable = EntityType.reachable(inbox.entityTypes());
    var session = new Session(triggeredTypes(reachable), responseTimeout);
    session.toVisit.add(new SessionEvent(inbox.requestRouting(), null, inbox.trigger().eventType(), Duration.ZERO));
    while (!session.toVisit.isEmpty()) {
      SessionEvent event = session.toVisit.removeFirst();
      if (event.entityType() instanceof EntityTypeGroup group) {
        for (EntityType included : reachable)
          if (group.includes(included))
            session.toVisit.addLast(new SessionEvent(included, event.state(), event.eventType(), event.elapsed()));
        continue;
      }
      // Followed again only if it may come later than before, as the actions after it may then be late
      Duration before = session.latest.get(new Visit(event.entityType().id(), event.state(), event.eventType().id()));
      if (before != null && before.compareTo(event.elapsed()) >= 0)
        continue;
      session.latest.put(new Visit(event.entityType().id(), event.state(), event.eventType().id()), event.elapsed());
      for (var entry : event.entityType().transitions().entrySet()) {
        if (event.state() != null && !entry.getKey().name().equals(event.state()))
          continue;
        for (TransitionModel<?, ?> transition : entry.getValue())
          if (transition.eventType().id().equals(event.eventType().id()))
            session.follow(transition, entry.getKey().name(), List.of(), List.of(), event);
      }
    }
  }

  /// The session of a request, as it is followed
  ///
  /// @param triggeredTypes the ids of the types of the events which are triggered at once, conditionally or when
  ///                       reversed, and so never the outcome of an action
  private record Session(
      Set<UUID> triggeredTypes,
      Duration responseTimeout,
      ArrayDeque<SessionEvent> toVisit,
      Map<Visit, Duration> latest
  ) {

    Session(Set<UUID> triggeredTypes, Duration responseTimeout) {
      this(triggeredTypes, responseTimeout, new ArrayDeque<>(), new HashMap<>());
    }

    /// Follows the transition of the event from the state to each transition it may choose, gathering the actions and
    /// the triggers which fire at once on the way, and the session from the state each of them leads to. A conditional
    /// trigger waits for its condition, and a delayed one isn't among the triggers. The triggers of a reversal are left
    /// out, as it is taken on a later rollback.
    ///
    /// @param state the state the entity is in after the transitions before, which a transition to itself keeps
    void follow(
        TransitionModel<?, ?> transition,
        String state,
        List<Action<?>> actionsBefore,
        List<EventTrigger<?, ?, ?>> triggersBefore,
        SessionEvent event
    ) {
      String after = transition.toState() != null ? transition.toState().name() : state;
      List<Action<?>> actions = new ArrayList<>(actionsBefore);
      actions.addAll(transition.actions());
      List<EventTrigger<?, ?, ?>> triggers = new ArrayList<>(triggersBefore);
      for (var trigger : transition.triggers())
        if (!(trigger instanceof EventTrigger.Conditional<?, ?, ?>))
          triggers.add(trigger);
      if (!transition.filters().isEmpty()) {
        for (var filter : transition.filters())
          follow(filter.alternative().model(), after, actions, triggers, event);
        return;
      }
      EntityType entityType = event.entityType();
      for (Action<?> action : actions) {
        // The actions of the transaction start together, when it is stored
        Duration outcomeAt = event.elapsed().plus(action.timeout());
        if (entityType instanceof EntityType.NotStored && outcomeAt.compareTo(responseTimeout) >= 0)
          throw new IllegalArgumentException(
              "The action " + action.name() + " of " + entityType.name() + ", which isn't stored, is taken in the " +
              "session of a request with the timeout " + action.timeout() +
              (event.elapsed().isZero() ? "" : ", after the actions before it in the session, which may take " +
                  event.elapsed() + ",") +
              " so its outcome may come " + outcomeAt + " into the session, which isn't sooner than the response " +
              "timeout " + responseTimeout + ". The request would be answered with 504 Gateway Timeout before its " +
              "outcome comes. Give it a shorter timeout, e.g. the inflight timeout of an outbox request, or a longer " +
              "response timeout."
          );
        // No later than the response timeout, which the outcomes after it would pass anyway, so that the session is
        // followed again a limited number of times
        Duration elapsed = outcomeAt.compareTo(responseTimeout) < 0 ? outcomeAt : responseTimeout;
        // Its outcome, an event on the same entity, is processed in the session
        for (String outcomeState : statesInTheMeantime(entityType, after))
          entityType.transitions().entrySet().stream()
              .filter(entry -> entry.getKey().name().equals(outcomeState))
              .flatMap(entry -> entry.getValue().stream())
              .filter(outcome -> !triggeredTypes.contains(outcome.eventType().id()))
              .forEach(outcome -> toVisit.addLast(new SessionEvent(entityType, outcomeState, outcome.eventType(), elapsed)));
      }
      for (EventTrigger<?, ?, ?> trigger : triggers)
        toVisit.addLast(trigger.entityType() != null
            ? new SessionEvent(trigger.entityType(), null, trigger.eventType(), event.elapsed())
            : new SessionEvent(entityType, after, trigger.eventType(), event.elapsed()));
    }

    /// The state and the states an entity of the type may be taken to from it by events triggered at once, while the
    /// outcome of its action is on its way
    private Set<String> statesInTheMeantime(EntityType entityType, String state) {
      Set<String> states = new HashSet<>();
      var toVisit = new ArrayDeque<String>();
      toVisit.add(state);
      while (!toVisit.isEmpty()) {
        String from = toVisit.removeFirst();
        if (!states.add(from))
          continue;
        for (var entry : entityType.transitions().entrySet())
          if (entry.getKey().name().equals(from))
            for (TransitionModel<?, ?> transition : entry.getValue())
              if (triggeredTypes.contains(transition.eventType().id()))
                statesAfter(transition, from, toVisit);
      }
      return states;
    }

    /// Adds the states the transition from the state may take its entity to, through the transitions it may choose
    private static void statesAfter(TransitionModel<?, ?> transition, String state, ArrayDeque<String> states) {
      String after = transition.toState() != null ? transition.toState().name() : state;
      if (transition.filters().isEmpty())
        states.addLast(after);
      for (var filter : transition.filters())
        statesAfter(filter.alternative().model(), after, states);
    }

  }

  /// The ids of the types of the events the transitions of the entity types trigger at once, conditionally or when
  /// reversed, so never as the outcome of an action, as `Replay` takes them. Not those they trigger delayed only, e.g.
  /// `TimeoutExpired` of an outbox request, which an action may give as its outcome too.
  private static Set<UUID> triggeredTypes(List<EntityType> entityTypes) {
    Set<UUID> types = new HashSet<>();
    for (EntityType entityType : entityTypes)
      for (List<TransitionModel<?, ?>> transitions : entityType.transitions().values())
        for (TransitionModel<?, ?> transition : transitions)
          addTriggeredTypes(transition, types);
    return types;
  }

  private static void addTriggeredTypes(TransitionModel<?, ?> transition, Set<UUID> types) {
    transition.triggers().forEach(trigger -> types.add(trigger.eventType().id()));
    if (transition.reverseModel() != null)
      transition.reverseModel().triggers().forEach(trigger -> types.add(trigger.eventType().id()));
    for (var filter : transition.filters())
      addTriggeredTypes(filter.alternative().model(), types);
  }

  /// An event type triggered on an entity type in the session of a request, finding it in the named state, or in any
  /// state if it is null, as late as the time elapsed into the session
  private record SessionEvent(EntityType entityType, String state, EventType<?, ?> eventType, Duration elapsed) {}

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
