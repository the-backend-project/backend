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
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/// The OpenAPI description of an inbox, and the inbox request serving it, see
/// [HttpInbox#openApi(String, String)].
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
  /// @param description the OpenAPI description, as JSON, made when it is first asked for
  /// @throws IllegalArgumentException if the path is not a valid path template
  static HttpInboxRequest<Void> request(String path, Supplier<String> description) {
    Objects.requireNonNull(description);
    PathTemplate template = PathTemplate.parse(Objects.requireNonNull(path, "path"));
    EntityType openApi = EntityType.notStored("OpenApi", entityTypeId, () -> Map.<State, List<TransitionModel<?, ?>>>of(
        Begin, List.of(
            onEvent(DescriptionRequested).to(States.Served)
                .assemble(_ -> description.get())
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

  /// The OpenAPI description of the requests, as JSON. A request without a description is left out, as is one whose
  /// requests all match the path template of one before it with the same method, e.g. `GET /orders/{orderId}` or
  /// `GET /orders/new` after `GET /orders/{id}`, as the inbox routes a request to the first one matching it. A path
  /// with the same literal segments and parameters as one before it, e.g. `DELETE /orders/{orderId}` after
  /// `GET /orders/{id}`, is spelled as that one, with its parameters renamed, as OpenAPI doesn't allow both.
  ///
  /// The path of the description itself, which the inbox request serving it takes the `GET` requests of before any
  /// other, is taken as a path before them, as are the paths of the requests without a description which are matched
  /// by a path template, e.g. as their rollbacks are matched by a predicate. A request or rollback matched by a
  /// predicate isn't taken into account, as what it matches can't be told, so a request after it which it takes the
  /// requests of is in the description. A request left out has its rollback left out too, and a request whose rollback
  /// is left out doesn't refer to it.
  ///
  /// The version of the description, in `info`, is made of its paths (see [#documentVersion(ObjectNode)]).
  ///
  /// @param path the path the description is served at
  static String description(List<HttpInboxRequest<?>> requests, String path, String title) {
    ObjectNode document = nodes.objectNode().put("openapi", version);
    ObjectNode info = document.putObject("info").put("title", Objects.requireNonNull(title, "title"));
    var paths = new Paths(document.putObject("paths"));
    paths.place(new Endpoint(Method.GET, path, List.of()));
    for (HttpInboxRequest<?> request : requests) {
      // The endpoints of every request are placed, in the order the inbox routes to them, also of one which is left
      // out or has no description, as they take the requests a later one would take
      var placement = request.endpoint().flatMap(paths::place);
      var rollbackPlacement = request.rollbackEndpoint().flatMap(paths::place);
      var description = request.description();
      if (description.isEmpty() || placement.isEmpty())
        continue;
      RequestDescription d = description.get();
      paths.put(placement.get(), operation(d, placement.get().rename(), rollbackPlacement.isPresent()));
      rollbackPlacement.ifPresent(p -> paths.put(p, rollbackOperation(d.name(), d.rollback().get(), p.rename())));
    }
    info.put("version", documentVersion(document.withObject("paths")));
    return mapper.writeValueAsString(document);
  }

  /// The version of a description with the paths: the first 8 hexadecimal digits of the SHA-256 digest of their
  /// canonical JSON (see [#canonical(JsonNode)]). OpenAPI's `info.version` is the version of the description, rather
  /// than of the application, so it changes when the paths change, and stays the same across builds and deployments
  /// of an application whose paths don't change.
  static String documentVersion(ObjectNode paths) {
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(canonical(paths)));
      return HexFormat.of().formatHex(digest, 0, 4);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("Every Java platform has SHA-256", e);
    }
  }

  /// A copy of the JSON in which the order of nothing depends on the order Jackson finds the properties of a content
  /// type in, which the JVM doesn't guarantee to be the same from run to run, e.g. for properties set by methods: the
  /// properties of every object are sorted by name, and so are the names in the `required` arrays of the schemas,
  /// which JSON Schema takes as a set. Every other array keeps its order, which means something, e.g. of the parameters
  /// of a path or the constants of an enum.
  private static JsonNode canonical(JsonNode node) {
    if (node instanceof ObjectNode object) {
      ObjectNode copy = nodes.objectNode();
      object.propertyNames().stream().sorted().forEach(name -> {
        JsonNode value = object.get(name);
        copy.set(name, name.equals("required") && value instanceof ArrayNode names ? sorted(names) : canonical(value));
      });
      return copy;
    }
    if (node instanceof ArrayNode array) {
      ArrayNode copy = nodes.arrayNode();
      array.forEach(element -> copy.add(canonical(element)));
      return copy;
    }
    return node;
  }

  private static ArrayNode sorted(ArrayNode names) {
    ArrayNode copy = nodes.arrayNode();
    names.valueStream().map(JsonNode::asString).sorted().forEach(copy::add);
    return copy;
  }

  /// Checks that the operations of the description of the requests have different ids, as OpenAPI requires: the name
  /// of each request with a description, and `Rollback` and the name of its rollback
  ///
  /// @throws IllegalArgumentException if two operations would have the same id
  static void checkOperationIds(List<HttpInboxRequest<?>> requests) {
    var ids = new HashSet<String>();
    for (HttpInboxRequest<?> request : requests) {
      var description = request.description();
      if (description.isEmpty())
        continue;
      var names = new ArrayList<String>();
      names.add(description.get().name());
      description.get().rollback().ifPresent(_ -> names.add("Rollback" + description.get().name()));
      for (String name : names)
        if (!ids.add(name))
          throw new IllegalArgumentException("Two operations of the OpenAPI description are named " + name);
    }
  }

  /// Checks that the path of an inbox request matched before the others, e.g. `OpenApiRequest` or `HealthCheckRequest`,
  /// takes the requests of no inbox request or rollback which is matched by a path template, i.e. that none of them is
  /// a `GET` all of whose requests the path matches: it would never be routed to, but the MCP server would still make a
  /// tool of it. One matched by a predicate isn't checked, as what a predicate matches can't be told.
  ///
  /// @param path   the path of the `GET` requests the inbox request served first takes, a valid path template
  /// @param what   what it serves, for the message, e.g. `The OpenAPI description`
  /// @throws IllegalArgumentException if the path takes the requests of an inbox request or rollback
  static void checkNotTaken(List<HttpInboxRequest<?>> requests, String path, String what) {
    List<String> served = Paths.segments(path);
    for (HttpInboxRequest<?> request : requests) {
      for (var endpoint : List.of(request.endpoint(), request.rollbackEndpoint())) {
        if (endpoint.isPresent() && endpoint.get().method() == Method.GET
            && Paths.covers(served, Paths.segments(endpoint.get().pathTemplate())))
          throw new IllegalArgumentException(
              what + " at " + path + " takes the requests of " + request.name() + " ("
                  + endpoint.get().method() + " " + endpoint.get().pathTemplate() + ")");
      }
    }
  }

  /// The paths of the description, and the endpoints of the operations in them
  private static final class Paths {

    /// An endpoint of an operation in the description
    ///
    /// @param segments the segments of its path, with null for a parameter
    /// @param key      the path the operation is in
    private record Added(Method method, List<String> segments, String key) {}

    private final ObjectNode paths;
    private final List<Added> added = new ArrayList<>();

    Paths(ObjectNode paths) {
      this.paths = paths;
    }

    /// Where the operation of an endpoint goes
    ///
    /// @param key    the path the operation is in
    /// @param rename renames the parameters of the endpoint as the path names them
    record Placement(Method method, String key, UnaryOperator<String> rename) {}

    /// Where the operation of the endpoint goes, which is then taken, or empty if an endpoint before it with the method
    /// takes all its requests
    Optional<Placement> place(Endpoint endpoint) {
      List<String> segments = segments(endpoint.pathTemplate());
      for (Added earlier : added)
        if (earlier.method() == endpoint.method() && covers(earlier.segments(), segments))
          return Optional.empty();
      String key = endpoint.pathTemplate();
      UnaryOperator<String> rename = UnaryOperator.identity();
      for (Added earlier : added) {
        if (earlier.segments().equals(segments)) {
          key = earlier.key();
          var names = new HashMap<String, String>();
          List<String> earlierNames = segments(earlier.key(), true);
          List<String> ownNames = segments(endpoint.pathTemplate(), true);
          for (int i = 0; i < ownNames.size(); i++)
            if (segments.get(i) == null)
              names.put(ownNames.get(i), earlierNames.get(i));
          rename = name -> names.getOrDefault(name, name);
          break;
        }
      }
      added.add(new Added(endpoint.method(), segments, key));
      return Optional.of(new Placement(endpoint.method(), key, rename));
    }

    /// Puts the operation where it goes
    void put(Placement placement, ObjectNode operation) {
      String key = placement.key();
      ObjectNode path = paths.has(key) ? (ObjectNode) paths.get(key) : paths.putObject(key);
      path.set(placement.method().name().toLowerCase(Locale.ROOT), operation);
    }

    /// Whether every path the segments match is matched by the earlier ones, whose parameters match any segment but
    /// an empty one
    private static boolean covers(List<String> earlier, List<String> segments) {
      if (earlier.size() != segments.size())
        return false;
      for (int i = 0; i < earlier.size(); i++) {
        String segment = segments.get(i);
        boolean matches = earlier.get(i) == null ? !"".equals(segment) : earlier.get(i).equals(segment);
        if (!matches)
          return false;
      }
      return true;
    }

    private static List<String> segments(String template) {
      return segments(template, false);
    }

    /// The segments of a path template: a literal segment as it is, and a parameter as null, or as its name if
    /// `names`. A segment with a brace is a whole parameter, as the template is valid.
    private static List<String> segments(String template, boolean names) {
      var segments = new ArrayList<String>();
      for (String segment : template.substring(1).split("/", -1)) {
        boolean parameter = segment.startsWith("{");
        segments.add(!parameter ? segment : names ? segment.substring(1, segment.length() - 1) : null);
      }
      return segments;
    }

  }

  /// @param rollback whether the operation of the rollback is in the description
  private static ObjectNode operation(RequestDescription request, UnaryOperator<String> rename, boolean rollback) {
    String messageId = request.messageId().map(OpenApi::parameter).orElse(null);
    var descriptions = new LinkedHashMap<String, String>();
    for (Process process : request.processes())
      if (process.entity() instanceof Entity.Existing(Value.PathParameter(String parameter)))
        descriptions.putIfAbsent(parameter, "The id of the " + process.entityType().name());
    if (messageId != null)
      descriptions.put(messageId, "The message id of the request: a new unique value for a new request, the same when retrying it");
    var text = new StringBuilder();
    String processes = request.processes().stream().map(p -> process(p, rename)).collect(Collectors.joining("; otherwise "));
    if (!processes.isEmpty())
      text.append("Triggers ").append(processes).append('.');
    if (request.messageId().isPresent())
      text.append(text.isEmpty() ? "" : " ").append("The request is processed once for each ")
          .append(messageId != null ? rename.apply(messageId) : "message id")
          .append(": a request with the message id of an earlier one gets the response of the first, so that a retry,"
              + " e.g. after a timeout, isn't processed twice.");
    if (rollback)
      text.append(text.isEmpty() ? "" : " ").append("It can be rolled back with Rollback").append(request.name()).append('.');
    ObjectNode operation = nodes.objectNode().put("operationId", request.name());
    if (!text.isEmpty())
      operation.put("description", text.toString());
    return withRequest(operation, request.endpoint(), request.content(), descriptions, rename);
  }

  private static ObjectNode rollbackOperation(String name, RequestDescription.Rollback rollback, UnaryOperator<String> rename) {
    var descriptions = new LinkedHashMap<String, String>();
    String messageId = parameter(rollback.messageId());
    if (messageId != null)
      descriptions.put(messageId, "The message id of the " + name + " request to roll back");
    ObjectNode operation = nodes.objectNode()
        .put("operationId", "Rollback" + name)
        .put("description", "Rolls back a request of " + name + ". Rolling back the same request again does nothing more.");
    return withRequest(operation, rollback.endpoint(), rollback.content(), descriptions, rename);
  }

  /// The operation with the parameters of the path, renamed as the path it is in names them, the request body of the
  /// content, and the default response
  private static ObjectNode withRequest(
      ObjectNode operation,
      Endpoint endpoint,
      Content content,
      Map<String, String> descriptions,
      UnaryOperator<String> rename
  ) {
    if (!endpoint.pathParameters().isEmpty()) {
      ArrayNode parameters = operation.putArray("parameters");
      for (String name : endpoint.pathParameters()) {
        ObjectNode parameter = parameters.addObject()
            .put("name", rename.apply(name))
            .put("in", "path")
            .put("required", true)
            .put("description", descriptions.getOrDefault(name, "The parameter " + rename.apply(name) + " of the path"));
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

  private static String process(Process process, UnaryOperator<String> rename) {
    String entity = switch (process.entity()) {
      case Entity.New() -> "a new " + process.entityType().name();
      case Entity.Existing(Value.PathParameter(String parameter)) -> "the " + process.entityType().name() + " " + rename.apply(parameter);
      case Entity.Existing(Value.Undescribed()), Entity.Undescribed() -> "a " + process.entityType().name();
    };
    return process.eventType().name() + " on " + entity + process.condition().map(c -> " when " + c).orElse("");
  }

}
