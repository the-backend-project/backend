package com.github.thxmasj.backend.http.inbox;

import static com.github.thxmasj.backend.core.EntitySelector.entityIdFromSession;
import static com.github.thxmasj.backend.core.EntityType.Begin;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.State;
import com.github.thxmasj.backend.core.TransitionModel;
import com.github.thxmasj.backend.http.Headers;
import com.github.thxmasj.backend.http.HttpRequest.Method;
import com.github.thxmasj.backend.http.HttpResponse;
import com.github.thxmasj.backend.http.inbox.RequestDescription.Content;
import com.github.thxmasj.backend.http.inbox.RequestDescription.Endpoint;
import com.github.thxmasj.backend.http.inbox.RequestDescription.Entity;
import com.github.thxmasj.backend.http.inbox.RequestDescription.Process;
import com.github.thxmasj.backend.http.inbox.RequestDescription.Value;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/// The OpenAPI description of an inbox, and the inbox request serving it, see
/// [HttpInbox#openApi(String, String, String)].
///
/// The description has an operation for every inbox request with a [RequestDescription], and one for its rollback,
/// identified by the name of the request, and `Rollback` and the name for the rollback. Its parameters are those of the
/// path, and its request body the JSON Schema of the content (see [Content.Json#schema()]). An operation has only a
/// `default` response, as the application creates its responses with functions, which don't say what they give.
///
/// The inbox request is not stored, and has no description, so it isn't in the description itself. It triggers `OpenAPI description requested` on an `OpenApi` entity, which is not
/// stored either, and which responds with `OpenAPI description served`, so that serving the description needs no
/// database.
final class OpenApi {

  enum States implements State { Served }

  /// The OpenAPI description of the inbox is requested
  static final EventType<Void, Void> DescriptionRequested = EventType.of(
      "OpenAPI description requested",
      UUID.fromString("c6f1d2a8-3b7e-4a95-8e10-5d9f2b4c7a31")
  );

  /// The response with the OpenAPI description, as JSON
  static final ResponseEventType<String> DescriptionServed = new ResponseEventType<>(
      "OpenAPI description served",
      UUID.fromString("c6f1d2a8-3b7e-4a95-8e10-5d9f2b4c7a32"),
      DataType.string()
  );

  /// The id of the inbox request serving the description
  static final UUID requestId = UUID.fromString("c6f1d2a8-3b7e-4a95-8e10-5d9f2b4c7a33");

  private static final UUID entityTypeId = UUID.fromString("c6f1d2a8-3b7e-4a95-8e10-5d9f2b4c7a34");
  private static final String version = "3.1.0";
  private static final JsonNodeFactory nodes = JsonNodeFactory.instance;
  private static final JsonMapper mapper = JsonMapper.builder().build();

  private OpenApi() {}

  /// The inbox request answering `GET` requests of the path with the description, which is not stored. It is matched
  /// by a predicate, so that it has no [HttpInboxRequest#description()] of its own: it isn't one of the requests of the
  /// API, so it is neither in the description nor a tool of the MCP server.
  ///
  /// @param description the OpenAPI description, as JSON
  /// @throws IllegalArgumentException if the path is not a valid path template
  static HttpInboxRequest<Void> request(String path, String description) {
    Objects.requireNonNull(description);
    PathTemplate template = PathTemplate.parse(Objects.requireNonNull(path, "path"));
    EntityType openApi = EntityType.notStored("OpenApi", entityTypeId, () -> Map.<State, List<TransitionModel<?, ?>>>of(
        Begin, List.of(
            onEvent(DescriptionRequested).to(States.Served)
                .assemble(_ -> description)
                .trigger(DescriptionServed).with(d -> d).on(HttpInbox.Request).identifiedBy(entityIdFromSession())
                .output()
        ),
        States.Served, List.of()
    ));
    return HttpInboxRequest.matching(r -> r.method() == Method.GET && template.match(r.uri()) != null)
        .noContent()
        .notStored()
        .process(DescriptionRequested, openApi, HttpInboxRequest.newEntity())
        .response(DescriptionServed, c -> new HttpResponse<>(
            200,
            "OK",
            Headers.of("Content-Type", "application/json", "X-Correlation-Id", c.correlationId()),
            c.input().getBytes(UTF_8)
        ))
        .build("OpenApiRequest", requestId);
  }

  /// The OpenAPI description of the requests, as JSON. A request without a description is left out, as is a request
  /// with the method and path of one before it, which the inbox never routes a request to.
  static String description(List<HttpInboxRequest<?>> requests, String title, String apiVersion) {
    ObjectNode document = nodes.objectNode().put("openapi", version);
    document.putObject("info")
        .put("title", Objects.requireNonNull(title, "title"))
        .put("version", Objects.requireNonNull(apiVersion, "version"));
    ObjectNode paths = document.putObject("paths");
    for (HttpInboxRequest<?> request : requests) {
      var description = request.description();
      if (description.isEmpty())
        continue;
      RequestDescription d = description.get();
      add(paths, d.endpoint(), operation(d));
      d.rollback().ifPresent(rollback -> add(paths, rollback.endpoint(), rollbackOperation(d.name(), rollback)));
    }
    return mapper.writeValueAsString(document);
  }

  private static void add(ObjectNode paths, Endpoint endpoint, ObjectNode operation) {
    ObjectNode path = paths.has(endpoint.pathTemplate())
        ? (ObjectNode) paths.get(endpoint.pathTemplate())
        : paths.putObject(endpoint.pathTemplate());
    String method = endpoint.method().name().toLowerCase(Locale.ROOT);
    // The first request with the method and path takes them, as the inbox routes requests to the first one matching
    if (!path.has(method))
      path.set(method, operation);
  }

  private static ObjectNode operation(RequestDescription request) {
    String messageId = request.messageId().map(OpenApi::parameter).orElse(null);
    var descriptions = new LinkedHashMap<String, String>();
    for (Process process : request.processes())
      if (process.entity() instanceof Entity.Existing(Value.PathParameter(String parameter)))
        descriptions.putIfAbsent(parameter, "The id of the " + process.entityType().name());
    if (messageId != null)
      descriptions.put(messageId, "The message id of the request: a new unique value for a new request, the same when retrying it");
    var text = new StringBuilder();
    String processes = request.processes().stream().map(OpenApi::process).collect(Collectors.joining("; otherwise "));
    if (!processes.isEmpty())
      text.append("Triggers ").append(processes).append('.');
    if (request.messageId().isPresent())
      text.append(text.isEmpty() ? "" : " ").append("The request is processed once for each ")
          .append(messageId != null ? messageId : "message id")
          .append(": a request with the message id of an earlier one gets the response of the first, so that a retry,"
              + " e.g. after a timeout, isn't processed twice.");
    if (request.rollback().isPresent())
      text.append(text.isEmpty() ? "" : " ").append("It can be rolled back with Rollback").append(request.name()).append('.');
    ObjectNode operation = nodes.objectNode().put("operationId", request.name());
    if (!text.isEmpty())
      operation.put("description", text.toString());
    return withRequest(operation, request.endpoint(), request.content(), descriptions);
  }

  private static ObjectNode rollbackOperation(String name, RequestDescription.Rollback rollback) {
    var descriptions = new LinkedHashMap<String, String>();
    String messageId = parameter(rollback.messageId());
    if (messageId != null)
      descriptions.put(messageId, "The message id of the " + name + " request to roll back");
    ObjectNode operation = nodes.objectNode()
        .put("operationId", "Rollback" + name)
        .put("description", "Rolls back a request of " + name + ". Rolling back the same request again does nothing more.");
    return withRequest(operation, rollback.endpoint(), rollback.content(), descriptions);
  }

  /// The operation with the parameters of the path, the request body of the content, and the default response
  private static ObjectNode withRequest(ObjectNode operation, Endpoint endpoint, Content content, Map<String, String> descriptions) {
    if (!endpoint.pathParameters().isEmpty()) {
      ArrayNode parameters = operation.putArray("parameters");
      for (String name : endpoint.pathParameters()) {
        ObjectNode parameter = parameters.addObject()
            .put("name", name)
            .put("in", "path")
            .put("required", true)
            .put("description", descriptions.getOrDefault(name, "The parameter " + name + " of the path"));
        parameter.putObject("schema").put("type", "string").put("minLength", 1);
      }
    }
    switch (content) {
      case Content.None() -> {}
      case Content.Json json -> {
        ObjectNode body = operation.putObject("requestBody").put("required", true);
        body.putObject("content").putObject("application/json").set("schema", json.schema());
      }
      // Any content, which the request doesn't say more of
      case Content.Undescribed() -> operation.putObject("requestBody")
          .put("description", "The content of the request, which its description doesn't give")
          .putObject("content").putObject("*/*");
    }
    operation.putObject("responses").putObject("default").put("description", "The response of the application");
    return operation;
  }

  /// The name of the path parameter a value is, or null if it is read otherwise
  private static String parameter(Value value) {
    return value instanceof Value.PathParameter(String name) ? name : null;
  }

  private static String process(Process process) {
    String entity = switch (process.entity()) {
      case Entity.New() -> "a new " + process.entityType().name();
      case Entity.Existing(Value.PathParameter(String parameter)) -> "the " + process.entityType().name() + " " + parameter;
      case Entity.Existing(Value.Undescribed()), Entity.Undescribed() -> "a " + process.entityType().name();
    };
    return process.eventType().name() + " on " + entity + process.condition().map(c -> " when " + c).orElse("");
  }

}
