package com.github.thxmasj.backend.http.inbox;

import com.github.thxmasj.backend.core.Action;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.StateMachine;
import com.github.thxmasj.backend.core.TransitionModel;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpResponse;
import com.github.thxmasj.backend.http.inbox.HttpServer.Filter;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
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
  /// The time the outcome of an action of an entity type which isn't stored must come before the response timeout,
  /// since the response timeout also covers what comes before the action's timeout starts, e.g. reading the request,
  /// the filters and the transaction taking the action, and what comes after its outcome, e.g. the transaction of the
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
  ///                                  routing of the inbox, or an entity type which isn't stored, which the inbox's
  ///                                  requests reach, has an action whose timeout isn't at least
  ///                                  [#RESPONSE_MARGIN] shorter than the response timeout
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

  /// Refuses an action of an entity type which isn't stored, e.g. an outbox request which isn't stored, that the
  /// requests of the inbox reach and whose timeout isn't at least [#RESPONSE_MARGIN] shorter than the response timeout.
  /// Its outcome comes in the session of the request, so it must come before the response timeout passes, with time
  /// left to process it and respond, or the request is answered with 504 Gateway Timeout before the application can
  /// answer it better, e.g. with 502 Bad Gateway.
  private static void requireActionsWithinResponseTimeout(HttpInbox inbox, Duration responseTimeout) {
    for (EntityType entityType : EntityType.reachable(inbox.entityTypes())) {
      if (!(entityType instanceof EntityType.NotStored))
        continue;
      for (List<TransitionModel<?, ?>> transitions : entityType.transitions().values())
        for (TransitionModel<?, ?> transition : transitions)
          for (Action<?> action : actions(transition))
            if (action.timeout().plus(RESPONSE_MARGIN).compareTo(responseTimeout) > 0)
              throw new IllegalArgumentException(
                  "The action " + action.name() + " of " + entityType.name() + ", which isn't stored, has the " +
                  "timeout " + action.timeout() + ", which isn't at least " + RESPONSE_MARGIN + " before the response " +
                  "timeout " + responseTimeout + ", the time left to process its outcome and respond, so the request would be answered with 504 Gateway Timeout before its outcome " +
                  "comes. Give it a shorter timeout, e.g. the inflight timeout of an outbox request, or a longer " +
                  "response timeout."
              );
    }
  }

  /// The actions of the transition and of the transitions it may choose
  private static List<Action<?>> actions(TransitionModel<?, ?> transition) {
    var actions = new ArrayList<Action<?>>(transition.actions());
    for (var filter : transition.filters())
      actions.addAll(actions(filter.alternative().model()));
    return actions;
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
