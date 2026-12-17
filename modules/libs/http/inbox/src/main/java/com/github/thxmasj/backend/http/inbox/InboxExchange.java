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
  /// The time the outcome of an action taken in the session of a request must come before the response timeout, since
  /// the response timeout also covers what comes before the action's timeout starts, e.g. reading the request, the
  /// filters and the transaction taking the action, and what comes after its outcome, e.g. the transaction of the
  /// outcome and writing the response
  private static final Duration RESPONSE_MARGIN = Duration.ofSeconds(1);

  private final StateMachine stateMachine;
  private final HttpInbox inbox;
  private final Duration responseTimeout;
  private final List<Filter> filters;
  /// The filters in front of the inbox, built once, as the filters don't change
  private final Function<HttpRequest<byte[]>, Mono<HttpResponse<byte[]>>> chain;

  /// @throws NullPointerException if the response timeout is null
  /// @throws IllegalArgumentException if the response timeout is negative, the state machine doesn't run the request
  ///                                  routing of the inbox, or an entity type which isn't stored has an action, taken
  ///                                  in the session of a request, whose outcome may not come at least
  ///                                  [#RESPONSE_MARGIN] before the response timeout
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
  /// in the session of a request and may not give its outcome at least [#RESPONSE_MARGIN] before the response timeout
  /// passes. Its outcome comes in the session of the request, so it must come before then, with time left to process
  /// the outcome and respond, or the request is answered with 504 Gateway Timeout before the application can answer it
  /// better, e.g. with 502 Bad Gateway. The outcome may come as late as the
  /// action's timeout, counted from when the outcomes of the actions before it in the session came, as late as their
  /// timeouts too. Actions which may follow each other without end, e.g. one whose outcome takes it again, are taken
  /// to reach the response timeout.
  ///
  /// The session is followed from the event triggered on the request routing: the transitions taken on an event, with
  /// all the transitions they may choose, the events they trigger at once, on a group on the types it includes, and
  /// the outcomes of their actions, of the types each action declares ([Action#outcomes()]). Delayed and conditional
  /// triggers fire in sessions of their own, so they are not followed. An event triggered at once may find its entity
  /// in any state, as which entity of the type it is triggered on isn't known without the data. The outcome of an
  /// action may find its entity in the state the transition taking the action leads to, or in any state it may move on
  /// to from there while the outcome is on its way, e.g. on the outcome of another action.
  private static void requireActionsWithinResponseTimeout(HttpInbox inbox, Duration responseTimeout) {
    var session = Session.of(inbox);
    Map<Visit, Duration> latest = session.latest(responseTimeout);
    for (var entry : session.actions().entrySet()) {
      Duration elapsed = latest.get(entry.getKey());
      for (SessionAction taken : entry.getValue()) {
        Duration outcomeAt = elapsed.plus(taken.action().timeout());
        if (outcomeAt.plus(RESPONSE_MARGIN).compareTo(responseTimeout) > 0)
          throw new IllegalArgumentException(
              "The action " + taken.action().name() + " of " + taken.entityType().name() + ", which isn't stored, " +
              "is taken in the session of a request with the timeout " + taken.action().timeout() +
              (elapsed.isZero() ? "" : ", after the actions before it in the session, which may take " + elapsed + ",") +
              " so its outcome may come " + outcomeAt + " into the session, which isn't at least " + RESPONSE_MARGIN +
              " before the response timeout " + responseTimeout + ", the time left to process the outcome and " +
              "respond. The request would be answered with 504 Gateway Timeout before its " +
              "outcome comes. Give it a shorter timeout, e.g. the inflight timeout of an outbox request, or a longer " +
              "response timeout."
          );
      }
    }
  }

  /// The events which may come in the session of a request, with the events each of them may lead to in it, and how
  /// much later, and the actions not stored each of them takes
  ///
  /// @param next    the events each event leads to: those triggered at once, at once, and the outcomes of its actions,
  ///                as late as their timeouts
  /// @param actions the actions of entity types not stored the transitions taken on each event take
  private record Session(Visit start, Map<Visit, Map<Visit, Duration>> next, Map<Visit, List<SessionAction>> actions) {

    static Session of(HttpInbox inbox) {
      // The entity types a group triggered on stands for
      List<EntityType> reachable = EntityType.reachable(inbox.entityTypes());
      var session = new Session(
          new Visit(inbox.requestRouting(), null, inbox.trigger().eventType()),
          new HashMap<>(),
          new HashMap<>()
      );
      var toVisit = new ArrayDeque<Visit>();
      toVisit.add(session.start());
      while (!toVisit.isEmpty()) {
        Visit event = toVisit.removeFirst();
        if (session.next().containsKey(event))
          continue;
        session.next().put(event, new HashMap<>());
        for (var entry : event.entityType().transitions().entrySet()) {
          if (event.state() != null && !entry.getKey().name().equals(event.state()))
            continue;
          for (TransitionModel<?, ?> transition : entry.getValue())
            if (transition.eventType().id().equals(event.eventType().id()))
              session.follow(event, transition, entry.getKey().name(), List.of(), List.of(), reachable);
        }
        toVisit.addAll(session.next().get(event).keySet());
      }
      return session;
    }

    /// Follows the transition of the event from the state to each transition it may choose, gathering the actions and
    /// the triggers which fire at once on the way, and the events each of them leads to. A conditional trigger waits
    /// for its condition, and a delayed one isn't among the triggers. The triggers of a reversal are left out, as it is
    /// taken on a later rollback.
    ///
    /// @param state the state the entity is in after the transitions before, which a transition to itself keeps
    private void follow(
        Visit event,
        TransitionModel<?, ?> transition,
        String state,
        List<Action<?>> actionsBefore,
        List<EventTrigger<?, ?, ?>> triggersBefore,
        List<EntityType> reachable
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
          follow(event, filter.alternative().model(), after, actions, triggers, reachable);
        return;
      }
      EntityType entityType = event.entityType();
      Set<String> statesOnTheWay = actions.isEmpty() ? Set.of() : statesOnTheWay(entityType, after);
      for (Action<?> action : actions) {
        if (entityType instanceof EntityType.NotStored)
          this.actions.computeIfAbsent(event, _ -> new ArrayList<>()).add(new SessionAction(entityType, action));
        Set<UUID> outcomes = new HashSet<>();
        action.outcomes().forEach(outcome -> outcomes.add(outcome.id()));
        for (var entry : entityType.transitions().entrySet())
          if (statesOnTheWay.contains(entry.getKey().name()))
            for (TransitionModel<?, ?> outcome : entry.getValue())
              if (outcomes.contains(outcome.eventType().id()))
                leadsTo(event, new Visit(entityType, entry.getKey().name(), outcome.eventType()), action.timeout());
      }
      for (EventTrigger<?, ?, ?> trigger : triggers) {
        if (trigger.entityType() == null)
          leadsTo(event, new Visit(entityType, after, trigger.eventType()), Duration.ZERO);
        else if (trigger.entityType() instanceof EntityTypeGroup group) {
          for (EntityType included : reachable)
            if (group.includes(included))
              leadsTo(event, new Visit(included, null, trigger.eventType()), Duration.ZERO);
        } else
          leadsTo(event, new Visit(trigger.entityType(), null, trigger.eventType()), Duration.ZERO);
      }
    }

    private void leadsTo(Visit event, Visit next, Duration after) {
      this.next.get(event).merge(next, after, (a, b) -> a.compareTo(b) >= 0 ? a : b);
    }

    /// The state and the states an entity of the type may move on to from it, by any of its transitions, while the
    /// outcome of an action is on its way
    private static Set<String> statesOnTheWay(EntityType entityType, String state) {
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

    /// How late each event may come into the session, at most the response timeout: the latest of the times the events
    /// leading to it may come, and how much later it comes after them, by the Bellman-Ford algorithm for the longest
    /// paths. If the times still get later after as many rounds as there are events, the events go round in a loop
    /// with an action, so they and those they lead to may come as late as the response timeout.
    Map<Visit, Duration> latest(Duration responseTimeout) {
      Map<Visit, Duration> latest = new HashMap<>();
      latest.put(start, Duration.ZERO);
      Set<Visit> later = new HashSet<>();
      for (int round = 0; round <= next.size(); round++) {
        later.clear();
        for (var event : List.copyOf(latest.entrySet()))
          for (var lead : next.get(event.getKey()).entrySet()) {
            Duration at = event.getValue().plus(lead.getValue());
            Duration capped = at.compareTo(responseTimeout) < 0 ? at : responseTimeout;
            Duration before = latest.get(lead.getKey());
            if (before == null || capped.compareTo(before) > 0) {
              latest.put(lead.getKey(), capped);
              later.add(lead.getKey());
            }
          }
        if (later.isEmpty())
          return latest;
      }
      // In a loop, or led to by one
      var toVisit = new ArrayDeque<>(later);
      Set<Visit> looping = new HashSet<>();
      while (!toVisit.isEmpty()) {
        Visit event = toVisit.removeFirst();
        if (looping.add(event)) {
          latest.put(event, responseTimeout);
          toVisit.addAll(next.get(event).keySet());
        }
      }
      return latest;
    }

  }

  /// An action of an entity type not stored taken in the session of a request
  private record SessionAction(EntityType entityType, Action<?> action) {}

  /// An event type triggered on an entity type in the session of a request, finding it in the named state, or in any
  /// state if it is null. Events are the same if their entity types and event types have the same ids.
  private record Visit(EntityType entityType, String state, EventType<?, ?> eventType) {

    @Override
    public boolean equals(Object o) {
      return o instanceof Visit other
          && entityType.id().equals(other.entityType.id())
          && Objects.equals(state, other.state)
          && eventType.id().equals(other.eventType.id());
    }

    @Override
    public int hashCode() {
      return Objects.hash(entityType.id(), state, eventType.id());
    }

  }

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
