package com.github.thxmasj.backend.mcp;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.github.thxmasj.backend.http.Headers;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpRequest.Method;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/// The Model Context Protocol as the MCP server speaks it: JSON-RPC messages posted to one path, the Streamable HTTP
/// transport, each request answered with one JSON response rather than a stream of events, and no session. It serves
/// tools only.
final class Protocol {

  /// The path the MCP server is served at
  static final String Path = "/mcp";

  /// The versions of the protocol the server speaks, the latest first
  static final List<String> versions = List.of("2025-11-25", "2025-06-18", "2025-03-26");

  static final int parseError = -32700;
  static final int invalidRequest = -32600;
  static final int methodNotFound = -32601;
  static final int invalidParams = -32602;

  private static final JsonNodeFactory nodes = JsonNodeFactory.instance;
  private static final JsonMapper mapper = JsonMapper.builder().build();

  private Protocol() {}

  /// A response of the MCP server
  ///
  /// @param headers the header fields, in order
  /// @param body    the body, or empty for none
  record Reply(int status, List<Headers.Field> headers, String body) {

    Reply {
      headers = List.copyOf(headers);
    }

    /// A JSON-RPC message, answered with 200
    static Reply json(JsonNode message) {
      return json(200, message);
    }

    static Reply json(int status, JsonNode message) {
      return new Reply(status, List.of(new Headers.Field("Content-Type", "application/json")), mapper.writeValueAsString(message));
    }

    static Reply text(int status, String text) {
      return new Reply(status, List.of(new Headers.Field("Content-Type", "text/plain;charset=UTF-8")), text);
    }

    /// A notification or response of the client, accepted with no body
    static Reply accepted() {
      return new Reply(202, List.of(), "");
    }

    /// A request of a method the path isn't served with
    ///
    /// @param allowed the method it is served with
    static Reply methodNotAllowed(String allowed) {
      return new Reply(405, List.of(new Headers.Field("Allow", allowed)), "");
    }

    /// A request without the access token it needs, with the challenge of the `WWW-Authenticate` header
    static Reply unauthorized(String challenge) {
      return new Reply(401, List.of(new Headers.Field("Content-Type", "text/plain;charset=UTF-8"), new Headers.Field("WWW-Authenticate", challenge)), "Unauthorized\n");
    }

  }

  /// The JSON-RPC message of a request, if it is an object
  static Optional<ObjectNode> message(HttpRequest<byte[]> request) {
    if (request.body() == null)
      return Optional.empty();
    return message(new String(request.body(), UTF_8));
  }

  static Optional<ObjectNode> message(String body) {
    try {
      return mapper.readTree(body) instanceof ObjectNode object ? Optional.of(object) : Optional.empty();
    } catch (JacksonException e) {
      return Optional.empty();
    }
  }

  /// Whether the request is a call of a tool, posted to the path of the server from an origin it allows, with the
  /// name of the tool
  static boolean isToolCall(HttpRequest<byte[]> request, Set<String> allowedOrigins) {
    if (request.method() != Method.POST || !Path.equals(request.uri().getRawPath()))
      return false;
    if (!isAllowed(request.headerValue("Origin"), allowedOrigins) || !isSpoken(request.headerValue("MCP-Protocol-Version")))
      return false;
    return message(request)
        .filter(m -> m.hasNonNull("id") && "tools/call".equals(m.path("method").asString(null)))
        .filter(m -> m.path("params").path("name").isString())
        .isPresent();
  }

  /// Whether a request from the origin is served: one from a browser only if its origin is allowed, as a site the user
  /// visits mustn't call the tools, e.g. at a server on the user's own machine (DNS rebinding)
  static boolean isAllowed(String origin, Set<String> allowedOrigins) {
    return origin == null || allowedOrigins.contains(origin);
  }

  /// Whether the server speaks the version of the protocol the client says it uses, which a client which says none does
  static boolean isSpoken(String version) {
    return version == null || versions.contains(version);
  }

  /// A JSON-RPC response with the result
  static ObjectNode result(JsonNode id, JsonNode result) {
    ObjectNode response = nodes.objectNode().put("jsonrpc", "2.0");
    response.set("id", id);
    response.set("result", result);
    return response;
  }

  /// A JSON-RPC response with the error
  static ObjectNode error(JsonNode id, int code, String message) {
    ObjectNode response = nodes.objectNode().put("jsonrpc", "2.0");
    response.set("id", id != null ? id : nodes.nullNode());
    response.putObject("error").put("code", code).put("message", message);
    return response;
  }

  /// The result of a tool call, with a text, and the structured content if it isn't null
  static ObjectNode toolResult(String text, JsonNode structuredContent, boolean isError) {
    ObjectNode result = nodes.objectNode();
    result.putArray("content").addObject().put("type", "text").put("text", text);
    if (structuredContent != null)
      result.set("structuredContent", structuredContent);
    result.put("isError", isError);
    return result;
  }

  /// The result of `initialize`, in the version of the protocol the client asked for if the server speaks it, and
  /// otherwise the latest the server speaks
  static ObjectNode initializeResult(JsonNode params, String service) {
    JsonNode requested = params != null ? params.path("protocolVersion") : null;
    // Without a version the client speaks, or none at all, the latest the server speaks, which the client may refuse
    boolean spoken = requested != null && requested.isString() && versions.contains(requested.asString());
    ObjectNode result = nodes.objectNode().put("protocolVersion", spoken ? requested.asString() : versions.getFirst());
    result.putObject("capabilities").putObject("tools").put("listChanged", false);
    String version = Protocol.class.getPackage().getImplementationVersion();
    result.putObject("serverInfo")
        .put("name", Tools.name(service.toLowerCase().replace(' ', '-')) + "-mcp")
        .put("title", service + " MCP server")
        .put("version", version != null ? version : "0");
    result.put("instructions", "The tools send requests to the API of " + service + ", as the user the access token is of.");
    return result;
  }

}
