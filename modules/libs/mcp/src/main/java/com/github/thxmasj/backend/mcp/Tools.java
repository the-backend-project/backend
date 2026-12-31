package com.github.thxmasj.backend.mcp;

import static com.github.thxmasj.backend.core.Validated.invalid;
import static com.github.thxmasj.backend.core.Validated.valid;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.github.thxmasj.backend.core.Validated;
import com.github.thxmasj.backend.http.HttpRequest.Method;
import com.github.thxmasj.backend.http.inbox.HttpInboxRequest;
import com.github.thxmasj.backend.http.inbox.RequestDescription;
import com.github.thxmasj.backend.http.inbox.RequestDescription.Authorization;
import com.github.thxmasj.backend.http.inbox.RequestDescription.Content;
import com.github.thxmasj.backend.http.inbox.RequestDescription.Endpoint;
import com.github.thxmasj.backend.http.inbox.RequestDescription.Entity;
import com.github.thxmasj.backend.http.inbox.RequestDescription.Process;
import com.github.thxmasj.backend.http.inbox.RequestDescription.Value;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/// The tools of an MCP server: one for every inbox request of the application which has a [RequestDescription] whose
/// content is described, and one more for its rollback, if it has one. A request or rollback whose message id is read
/// otherwise than from a path parameter, e.g. from a header, has no tool, as a call couldn't give the message id. A tool call is made into a request of the
/// inbox request, by filling its path in from the arguments and taking its content from the argument `content`.
final class Tools {

  /// The argument a tool takes the content of its request in
  static final String contentArgument = "content";

  private static final JsonNodeFactory nodes = JsonNodeFactory.instance;
  // The properties sorted, so that a retry with the same content, its properties in another order, is sent as the same
  // body, which the application's inbox compares a retry with the first request by
  private static final JsonMapper mapper = JsonMapper.builder().enable(JsonNodeFeature.WRITE_PROPERTIES_SORTED).build();

  /// A tool
  ///
  /// @param name        the name of the tool, which is the name of the inbox request, or of its rollback
  /// @param description what the tool does, for the agent
  /// @param inputSchema the schema of the arguments: a string for each parameter of the path, and the content
  /// @param readOnly    whether the request only reads, as a `GET` does
  /// @param idempotent  whether the request may be sent again with the same arguments without doing more, as a `PUT`,
  ///                    a `DELETE`, a deduplicated request and a rollback may
  /// @param endpoint    the method and path of the request
  /// @param content     the content of the request, which is none or JSON
  /// @param scopes      the scopes the access token of a call must have, as far as the application says
  /// @param authorized  whether the application authorizes a call, with an access token or by a function which doesn't
  ///                    say what it requires, rather than accepting any
  /// @param bearerToken whether the application takes a bearer token of a call, as far as it says: not if it takes
  ///                    tokens bound to a key by DPoP only, which the MCP server can't send
  record Tool(
      String name,
      String description,
      ObjectNode inputSchema,
      boolean readOnly,
      boolean idempotent,
      Endpoint endpoint,
      Content content,
      List<String> scopes,
      boolean authorized,
      boolean bearerToken
  ) {

    Tool {
      scopes = List.copyOf(scopes);
    }

    /// The tool as `tools/list` lists it
    ObjectNode definition() {
      ObjectNode definition = nodes.objectNode()
          .put("name", name)
          .put("description", description);
      definition.set("inputSchema", inputSchema);
      ObjectNode annotations = definition.putObject("annotations").put("readOnlyHint", readOnly);
      if (!readOnly)
        annotations.put("idempotentHint", idempotent);
      return definition;
    }

    /// The request the arguments of a call make, or why they make none
    Validated<Request> request(JsonNode arguments) {
      if (arguments == null || arguments.isNull() || arguments.isMissingNode())
        arguments = nodes.objectNode();
      if (!arguments.isObject())
        return invalid("The arguments are not an object");
      var known = new ArrayList<>(endpoint.pathParameters());
      if (content instanceof Content.Json)
        known.add(contentArgument);
      for (String name : arguments.propertyNames()) {
        if (!known.contains(name))
          return invalid("The tool " + this.name + " takes no argument " + name);
      }
      String path = endpoint.pathTemplate();
      for (String parameter : endpoint.pathParameters()) {
        JsonNode value = arguments.get(parameter);
        if (value == null || value.isNull())
          return invalid("The argument " + parameter + " is required");
        if (!value.isString() && !value.isNumber())
          return invalid("The argument " + parameter + " is not a string");
        String text = value.asString();
        if (text.isEmpty())
          return invalid("The argument " + parameter + " is empty");
        // A dot segment would make the path another one, as a server or proxy normalizing it resolves it
        if (text.equals(".") || text.equals(".."))
          return invalid("The argument " + parameter + " is " + text + ", which a path can't have as a segment");
        path = path.replace("{" + parameter + "}", segment(text));
      }
      String body = null;
      if (content instanceof Content.Json) {
        JsonNode value = arguments.get(contentArgument);
        if (value == null || value.isNull())
          return invalid("The argument " + contentArgument + " is required");
        body = mapper.writeValueAsString(value);
      }
      return valid(new Request(endpoint.method(), path, body));
    }

  }

  /// A request a tool call makes
  ///
  /// @param path the path, with the parameters filled in
  /// @param body the JSON content, or null for none
  record Request(Method method, String path, String body) {}

  private final Map<String, Tool> tools;

  private Tools(Map<String, Tool> tools) {
    this.tools = tools;
  }

  /// The tools of the inbox requests which have a description
  ///
  /// @throws IllegalArgumentException if two tools have the same name
  static Tools of(Collection<? extends HttpInboxRequest<?>> requests) {
    var tools = new LinkedHashMap<String, Tool>();
    for (HttpInboxRequest<?> request : requests) {
      Optional<RequestDescription> description = request.description();
      if (description.isEmpty())
        continue;
      for (Tool tool : tools(description.get()))
        if (tools.putIfAbsent(tool.name(), tool) != null)
          throw new IllegalArgumentException("Two tools are named " + tool.name());
    }
    return new Tools(tools);
  }

  /// The tool of the name, or empty if there is none
  Optional<Tool> named(String name) {
    return Optional.ofNullable(tools.get(name));
  }

  /// The tools, in the order of the inbox requests
  List<Tool> all() {
    return List.copyOf(tools.values());
  }

  /// The scopes the tools require, in the order of the tools, each once
  List<String> scopes() {
    var scopes = new LinkedHashSet<String>();
    tools.values().forEach(tool -> scopes.addAll(tool.scopes()));
    return List.copyOf(scopes);
  }

  /// The tools as `tools/list` lists them
  ArrayNode definitions() {
    ArrayNode array = nodes.arrayNode();
    tools.values().forEach(tool -> array.add(tool.definition()));
    return array;
  }

  /// The tool of a request, and that of its rollback, of those whose content is described
  private static List<Tool> tools(RequestDescription request) {
    List<Tool> tools = new ArrayList<>();
    String name = name(request.name());
    // A deduplicated request whose message id a call couldn't give would be refused, every time
    boolean messageIdGiven = request.messageId().map(v -> parameter(v) != null).orElse(true);
    String messageId = request.messageId().map(Tools::parameter).orElse(null);
    String rollbackName = request.rollback()
        .filter(r -> described(r.content()) && parameter(r.messageId()) != null)
        .map(_ -> name("Rollback" + request.name()))
        .orElse(null);
    if (described(request.content()) && messageIdGiven) {
      Method method = request.endpoint().method();
      tools.add(new Tool(
          name,
          description(request, messageId, rollbackName),
          inputSchema(request.endpoint(), request.content(), parameterDescriptions(request, messageId)),
          method == Method.GET,
          method == Method.PUT || method == Method.DELETE || messageId != null,
          request.endpoint(),
          request.content(),
          scopes(request.authorization()),
          !(request.authorization() instanceof Authorization.None),
          takesBearerToken(request.authorization())
      ));
    }
    if (rollbackName != null) {
      var rollback = request.rollback().get();
      String parameter = parameter(rollback.messageId());
      Endpoint endpoint = rollback.endpoint();
      var descriptions = new LinkedHashMap<String, String>();
      descriptions.put(parameter, "The message id of the " + name + " request to roll back, as it was given to " + name);
      tools.add(new Tool(
          rollbackName,
          "Rolls back a request of the tool " + name + ". Sends " + endpoint.method() + " " + endpoint.pathTemplate()
              + " to the application. Rolling back the same request again does nothing more."
              + authorization(rollback.authorization()),
          inputSchema(endpoint, rollback.content(), descriptions),
          false,
          true,
          endpoint,
          rollback.content(),
          scopes(rollback.authorization()),
          !(rollback.authorization() instanceof Authorization.None),
          takesBearerToken(rollback.authorization())
      ));
    }
    return tools;
  }

  /// Whether a tool can send content of the kind, which it can if there is none or it is JSON
  private static boolean described(Content content) {
    return content instanceof Content.None || content instanceof Content.Json;
  }

  /// The name of the path parameter a value is, or null if it is read otherwise
  private static String parameter(Value value) {
    return value instanceof Value.PathParameter(String name) ? name : null;
  }

  /// The name of a tool, of the characters MCP allows in one
  static String name(String name) {
    String valid = name.replaceAll("[^A-Za-z0-9_.-]", "_");
    return valid.length() > 128 ? valid.substring(0, 128) : valid;
  }

  private static String description(RequestDescription request, String messageId, String rollbackName) {
    var text = new StringBuilder();
    text.append("Sends ").append(request.endpoint().method()).append(' ').append(request.endpoint().pathTemplate())
        .append(" to the application.");
    String processes = request.processes().stream().map(Tools::process).collect(Collectors.joining("; otherwise "));
    if (!processes.isEmpty())
      text.append(" It triggers ").append(processes).append('.');
    if (messageId != null)
      text.append(" The request is processed once for each ").append(messageId)
          .append(": give a new unique value for a new request, and the same value again when retrying it, e.g. after"
              + " a timeout, so that it isn't processed twice.");
    if (rollbackName != null)
      text.append(" It can be rolled back with the tool ").append(rollbackName).append('.');
    text.append(authorization(request.authorization()));
    return text.toString();
  }

  /// What a call needs to be authorized, as a sentence of the description, or empty if the application doesn't say
  private static String authorization(Authorization authorization) {
    return switch (authorization) {
      case Authorization.AccessToken(List<String> scopes, var _) when scopes.isEmpty() -> " It requires an access token.";
      case Authorization.AccessToken(List<String> scopes, var _) when scopes.size() == 1 -> " It requires an access token with the scope " + scopes.getFirst() + ".";
      case Authorization.AccessToken(List<String> scopes, var _) -> " It requires an access token with the scopes " + String.join(", ", scopes) + ".";
      case Authorization.None(), Authorization.Undescribed() -> "";
    };
  }

  /// Whether the application takes a bearer token, as far as it says
  private static boolean takesBearerToken(Authorization authorization) {
    return !(authorization instanceof Authorization.AccessToken token) || token.takesBearerToken();
  }

  /// The scopes an access token must have, or none if the application doesn't say
  private static List<String> scopes(Authorization authorization) {
    return authorization instanceof Authorization.AccessToken(List<String> scopes, var _) ? scopes : List.of();
  }

  private static String process(Process process) {
    String entity = switch (process.entity()) {
      case Entity.New() -> "a new " + process.entityType().name();
      case Entity.Existing(Value.PathParameter(String parameter)) -> "the " + process.entityType().name() + " " + parameter;
      case Entity.Existing(Value.Undescribed()), Entity.Undescribed() -> "a " + process.entityType().name();
    };
    return process.eventType().name() + " on " + entity + process.condition().map(c -> " when " + c).orElse("");
  }

  /// What the path parameters of a request are, those which say
  private static Map<String, String> parameterDescriptions(RequestDescription request, String messageId) {
    var descriptions = new LinkedHashMap<String, String>();
    for (Process process : request.processes())
      if (process.entity() instanceof Entity.Existing(Value.PathParameter(String parameter)))
        descriptions.putIfAbsent(parameter, "The id of the " + process.entityType().name());
    if (messageId != null)
      descriptions.put(messageId, "The message id of the request: a new unique value for a new request, the same when retrying it");
    return descriptions;
  }

  private static ObjectNode inputSchema(Endpoint endpoint, Content content, Map<String, String> descriptions) {
    ObjectNode schema = nodes.objectNode().put("type", "object");
    ObjectNode properties = schema.putObject("properties");
    ArrayNode required = nodes.arrayNode();
    for (String parameter : endpoint.pathParameters()) {
      ObjectNode property = properties.putObject(parameter).put("type", "string").put("minLength", 1);
      property.put("description", descriptions.getOrDefault(parameter, "The parameter " + parameter + " of the path"));
      required.add(parameter);
    }
    if (content instanceof Content.Json json) {
      ObjectNode contentSchema = json.schema();
      if (!contentSchema.has("description"))
        contentSchema.put("description", "The JSON content of the request");
      properties.set(contentArgument, contentSchema);
      required.add(contentArgument);
    }
    if (!required.isEmpty())
      schema.set("required", required);
    schema.put("additionalProperties", false);
    return schema;
  }

  /// A value as a segment of a path, encoded so that the inbox request decodes it as the value
  private static String segment(String value) {
    // URLEncoder encodes a space as a plus, which a path takes as a plus
    return URLEncoder.encode(value, UTF_8).replace("+", "%20");
  }

}
