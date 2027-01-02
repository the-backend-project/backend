package com.github.thxmasj.backend.http.inbox;

import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EventTrigger;
import com.github.thxmasj.backend.core.database.DatabaseWakeup;
import com.github.thxmasj.backend.core.internal.Memoized;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpResponse;
import com.github.thxmasj.backend.transport.inbox.InboxRouting;
import com.github.thxmasj.backend.transport.inbox.RequestDefinition;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;

/// The entity types of an inbox. The responses of the requests are checked when the entity types are first asked
/// for, e.g. by the state machine, rather than when the inbox is created, which asks for no transitions, so that the
/// inbox may be a constant declared before the entity types of the application and what their transitions refer to.
final class InboxEntityTypes implements HttpInbox {

  private final InboxRouting<HttpRequest<byte[]>, HttpResponse<byte[]>, Refused> requestRouting;
  private final List<HttpInboxRequest<?>> requests;
  private final Memoized<List<EntityType>> entityTypes;
  private final String correlationIdHeader;
  private final EventTrigger.Immediate<HttpRequest<byte[]>, HttpRequest<byte[]>, ?> trigger;

  private InboxEntityTypes(List<HttpInboxRequest<?>> requests) {
    this(requests, "X-Correlation-Id");
  }

  private InboxEntityTypes(List<HttpInboxRequest<?>> requests, String correlationIdHeader) {
    this.requestRouting = new InboxRouting<>(
        "RequestRouting",
        UUID.fromString("20755705-fc81-4228-a1a7-5e13d6e3c153"),
        requests.stream().<RequestDefinition<HttpRequest<byte[]>, HttpResponse<byte[]>, Refused, ?>>map(HttpInboxRequest::definition).toList(),
        HttpInboxEventTypes.TRANSPORT
    );
    this.requests = List.copyOf(requests);
    this.entityTypes = new Memoized<>(this::checkedEntityTypes, "entity types of the inbox");
    this.correlationIdHeader = correlationIdHeader;
    this.trigger = trigger(requestRouting, correlationIdHeader);
  }

  /// The inbox with the entity types of the other, the same instances, so that a state machine running the one runs
  /// the other
  private InboxEntityTypes(InboxEntityTypes other, String correlationIdHeader) {
    this.requestRouting = other.requestRouting;
    this.requests = other.requests;
    this.entityTypes = other.entityTypes;
    this.correlationIdHeader = correlationIdHeader;
    this.trigger = trigger(requestRouting, correlationIdHeader);
  }

  static InboxEntityTypes of(List<HttpInboxRequest<?>> requests) {
    return new InboxEntityTypes(requests);
  }

  private static EventTrigger.Immediate<HttpRequest<byte[]>, HttpRequest<byte[]>, ?> trigger(
      EntityType requestRouting,
      String correlationIdHeader
  ) {
    return EventTrigger.trigger(RequestReceived, requestRouting)
        .withCorrelationId(request -> correlationId(request, correlationIdHeader));
  }

  private static String correlationId(HttpRequest<byte[]> request, String correlationIdHeader) {
    String correlationId = request.headerValue(correlationIdHeader);
    if (correlationId == null || correlationId.isBlank())
      return "SYS-" + ThreadLocalRandom.current().nextLong(1000000000000000000L, Long.MAX_VALUE);
    return correlationId;
  }

  @Override
  public HttpInbox correlationIdHeader(String correlationIdHeader) {
    return new InboxEntityTypes(this, correlationIdHeader);
  }

  @Override
  public HttpInbox openApi(String path, String title) {
    if (requests.stream().anyMatch(r -> r.id().equals(OpenApi.requestId)))
      throw new IllegalArgumentException("The inbox already serves an OpenAPI description");
    Objects.requireNonNull(title, "title");
    OpenApi.checkOperationIds(requests);
    // Made of the schemas of the content types when it is first requested, rather than when the inbox is created,
    // which may be a constant, so that a content type Jackson can't describe fails the requests of the description
    // only
    var description = new Memoized<>(() -> OpenApi.description(requests, path, title), "OpenAPI description");
    // Checks the path, which the check of the requests it takes needs to be valid
    var openApiRequest = OpenApi.request(path, description);
    OpenApi.checkNotTaken(requests, path, "The OpenAPI description");
    var withOpenApi = new ArrayList<HttpInboxRequest<?>>();
    withOpenApi.add(openApiRequest);
    withOpenApi.addAll(requests);
    return new InboxEntityTypes(withOpenApi, correlationIdHeader);
  }

  @Override
  public HttpInbox healthCheck(String path) {
    if (requests.stream().anyMatch(r -> r.id().equals(HealthCheck.requestId)))
      throw new IllegalArgumentException("The inbox already answers health checks");
    // Checks the path, which the check of the requests it takes needs to be valid
    var healthCheckRequest = HealthCheck.request(path);
    OpenApi.checkNotTaken(requests, path, "The health check");
    var withHealthCheck = new ArrayList<HttpInboxRequest<?>>();
    withHealthCheck.add(healthCheckRequest);
    withHealthCheck.addAll(requests);
    return new InboxEntityTypes(withHealthCheck, correlationIdHeader);
  }

  @Override
  public HttpInbox wakeupPage(DatabaseWakeup wakeup, Duration retryAfter, Function<Duration, String> page) {
    if (requests.stream().anyMatch(r -> r.id().equals(WakeupPage.requestId)))
      throw new IllegalArgumentException("The inbox already serves a wake-up page");
    var withWakeupPage = new ArrayList<HttpInboxRequest<?>>();
    withWakeupPage.add(WakeupPage.request(wakeup, retryAfter, page));
    withWakeupPage.addAll(requests);
    return new InboxEntityTypes(withWakeupPage, correlationIdHeader);
  }

  @Override
  public EntityType requestRouting() {
    return requestRouting;
  }

  @Override
  public List<HttpInboxRequest<?>> requests() {
    return requests;
  }

  /// @throws IllegalArgumentException if an inbox request doesn't take a response its processes may give
  @Override
  public List<EntityType> entityTypes() {
    return entityTypes.get();
  }

  @Override
  public EventTrigger.Immediate<HttpRequest<byte[]>, HttpRequest<byte[]>, ?> trigger() {
    return trigger;
  }

  /// The routing and the requests. The `MessageIds` and `Index` of the transport inbox are not among them: the state
  /// machine runs them with the entity types the transitions trigger events on, so only if an inbox request claims a
  /// message id or a one-time id, or is stored and indexed. An inbox which stores nothing then needs no database.
  private List<EntityType> checkedEntityTypes() {
    requestRouting.checkReplies();
    var entityTypes = new ArrayList<EntityType>();
    entityTypes.add(requestRouting);
    entityTypes.addAll(requests);
    return List.copyOf(entityTypes);
  }
}
