package com.github.thxmasj.backend.mcp;

import static com.github.thxmasj.backend.core.EntityType.Begin;
import static com.github.thxmasj.backend.core.EntitySelector.entityIdFromSession;
import static com.github.thxmasj.backend.core.EntitySelector.newEntityId;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static com.github.thxmasj.backend.core.Tuples.tuple;
import static com.github.thxmasj.backend.core.Validated.valid;
import static com.github.thxmasj.backend.http.inbox.HttpInbox.Request;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.Severity;
import com.github.thxmasj.backend.core.State;
import com.github.thxmasj.backend.core.TransitionModel;
import com.github.thxmasj.backend.core.Tuples.Tuple2;
import com.github.thxmasj.backend.core.Validated;
import com.github.thxmasj.backend.http.Headers;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpRequest.Method;
import com.github.thxmasj.backend.http.HttpResponse;
import com.github.thxmasj.backend.http.inbox.HttpInbox;
import com.github.thxmasj.backend.http.inbox.HttpInboxRequest;
import com.github.thxmasj.backend.http.inbox.ResponseEventType;
import com.github.thxmasj.backend.http.outbox.HttpClient;
import com.github.thxmasj.backend.http.outbox.HttpOutbox;
import com.github.thxmasj.backend.mcp.Protocol.Reply;
import com.github.thxmasj.backend.mcp.Tools.Tool;
import com.github.thxmasj.backend.transport.outbox.AtMostOnce;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/// The MCP server as a model: every request it receives is an inbox request, and every decision a transition.
///
/// A tool call is an entity, `McpToolCall`, which sends the request the call makes to the application by an outbox
/// request, `McpToolRequest`, and answers the agent with the application's response. The access token of the agent is
/// passed on to the application, which authorizes the request as it authorizes any. The other messages, e.g.
/// `initialize` and `tools/list`, are entities of their own, `McpMessage`, answered at once.
///
/// Nothing is stored: the tool calls, the messages and their requests are entities of the session only, so the MCP
/// server runs without a database. The application stores the requests of the tool calls and its responses in its own
/// event log, as it stores any, and the MCP server's listener writes the outcomes of the tool calls for the monitoring,
/// without their data, so without the access tokens.
final class Calls {

  enum States implements State {
    Calling,
    Completed,
    Rejected,
    NotSent,
    Unknown
  }

  enum MessageStates implements State {
    Answered
  }

  /// A tool called
  ///
  /// @param id            the id of the JSON-RPC request, by which the response is matched to it
  /// @param tool          the name of the tool
  /// @param arguments     the arguments
  /// @param authorization the `Authorization` header of the agent's request, passed on to the application, or null
  record Call(JsonNode id, String tool, JsonNode arguments, String authorization) {}

  /// A tool call which can't be made: the tool doesn't exist, or the arguments are invalid
  ///
  /// @param unknownTool whether there is no tool of the name, which is a JSON-RPC error rather than an error of the
  ///                    tool the agent may correct the arguments of
  record Rejection(JsonNode id, String tool, String reason, boolean unknownTool) {}

  /// The application's response to the request of a tool call
  ///
  /// @param correlationId   the `X-Correlation-Id` of the response, by which the request is found in the application's
  ///                        event log, or null
  /// @param contentType     the `Content-Type` of the response, or null
  /// @param wwwAuthenticate the `WWW-Authenticate` of the response, a challenge for a token, or null
  /// @param location        the `Location` of the response, e.g. of a resource it created, or null
  /// @param body            the body, or empty for none
  record ToolResponse(
      int status,
      String reasonPhrase,
      String correlationId,
      String contentType,
      String wwwAuthenticate,
      String location,
      String body
  ) {

    /// The status code, and the reason phrase if the response has one
    String statusLine() {
      return reasonPhrase == null || reasonPhrase.isEmpty() ? Integer.toString(status) : status + " " + reasonPhrase;
    }

  }

  /// A message which isn't a tool call
  ///
  /// @param origin           the `Origin` header, or null
  /// @param version          the `MCP-Protocol-Version` header, or null
  /// @param hasAuthorization whether the message has an `Authorization` header, which isn't kept, as the message has
  ///                         nothing to pass it on to
  /// @param body             the body, or null for none
  record Message(String method, String path, String origin, String version, boolean hasAuthorization, String body) {}

  /// A tool call received. It is never an event of its own, as the transition takes one of its outcomes instead.
  static final EventType<Call, Void> ToolCallReceived = EventType.of(
      "Tool call received",
      UUID.fromString("de91a1b1-ddf9-4332-bb69-c4a7687cb18e"),
      DataType.json(Call.class),
      DataType.none()
  );
  /// The request of a tool call sent to the application
  static final EventType<Call, Call> ToolRequestSent = EventType.of(
      "Tool request sent",
      UUID.fromString("1b3e8cba-dec5-447f-a47e-d8d9b2fab938"),
      DataType.json(Call.class)
  );
  /// A call of a tool which doesn't exist, or with invalid arguments
  static final EventType<Rejection, Rejection> ToolCallRejected = EventType.of(
      "Tool call rejected",
      UUID.fromString("31b4b53b-c1bc-4a6f-b218-7e150b361556"),
      DataType.json(Rejection.class)
  );
  /// The application responded to the request of a tool call, with any status
  static final EventType<ToolResponse, ToolResponse> ToolResponseReceived = EventType.of(
      "Tool response received",
      UUID.fromString("b50fe5d2-2c47-4dfd-9a88-294a013f2f44"),
      DataType.json(ToolResponse.class)
  );
  /// The request of a tool call certainly wasn't sent, e.g. as the application couldn't be reached
  static final EventType<Void, Void> ToolRequestNotSent = EventType.of(
      "Tool request not sent",
      UUID.fromString("718ceaa7-7530-4996-bc6d-5322ca372f1f")
  );
  /// No response came in time to the request of a tool call, so whether the application processed it is unknown
  static final EventType<Void, Void> ToolResponseMissing = EventType.of(
      "Tool response missing",
      UUID.fromString("c35359f8-4eb3-4223-95d3-efda9a9f4ed1")
  );
  /// A message which isn't a tool call received
  static final EventType<Message, Message> MessageReceived = EventType.of(
      "Message received",
      UUID.fromString("7dcf25bf-7bfb-4cc0-a9e8-5f10f1bffb57"),
      DataType.json(Message.class)
  );

  static final ResponseEventType<Reply> ReplyCreated = new ResponseEventType<>(
      "MCP reply created",
      UUID.fromString("a01a8b3b-0bf2-4149-842d-446e68776555"),
      DataType.json(Reply.class)
  );

  private static final JsonNodeFactory nodes = JsonNodeFactory.instance;

  private final McpServer.Config config;
  private final String service;
  private final Tools tools;
  private final EntityType toolCall;
  private final EntityType message;
  private final AtMostOnce.NotStored<HttpRequest<byte[]>> toolRequest;
  private final HttpInbox inbox;

  /// @param forwarder the HTTP client the requests to the application are sent with
  Calls(String service, McpServer.Config config, Tools tools, HttpClient forwarder) {
    this.service = service;
    this.config = config;
    this.tools = tools;
    // Of the session only, as is everything of the MCP server, which runs without a database
    this.toolCall = EntityType.notStored("McpToolCall", UUID.fromString("21cf74ea-7f8c-4bd6-9c79-9b8c1393f356"), this::toolCallTransitions);
    this.message = EntityType.notStored("McpMessage", UUID.fromString("d55b67fc-55ff-40c8-86d1-619cc804c108"), this::messageTransitions);
    // Not stored, as the application stores the request and its response. The tool call is answered in the session of the request, also when the application doesn't respond.
    this.toolRequest = HttpOutbox.atMostOnce()
        // A request without content has no body, which a string couldn't be
        .requestPayloadType(DataType.binary())
        .responsePayloadType(DataType.string())
        .forwarder(forwarder)
        .inflightTimeout(config.toolTimeout())
        .processType(toolCall)
        .onNotSent(ToolRequestNotSent)
        .onMissingResponse(ToolResponseMissing)
        .contentParser(m -> valid(m.body() != null ? new String(m.body(), UTF_8) : ""))
        .onSuccess(ToolResponseReceived, Calls::toolResponse)
        // Every response is told the agent, whatever its status
        .isAccepted(_ -> true)
        .isRejected(_ -> false)
        .isRejectedByInvalidResponse(_ -> false)
        .notStored()
        .build("McpToolRequest", UUID.fromString("5f6ded08-e6c2-405a-806e-7e41cf459352"));
    HttpInboxRequest<Call> toolCallRequest = HttpInboxRequest
        // A call without an access token to a protected resource is a message, answered with a challenge of the MCP
        // server's own
        .matching(m -> Protocol.isToolCall(m, config.allowedOrigins()) && (config.protectedResource().isEmpty() || m.headerValue("Authorization") != null))
        .contentParser(Calls::call)
        .notStored()
        .process(ToolCallReceived, toolCall, r -> r.body(), HttpInboxRequest.newEntity())
        .response(ReplyCreated, c -> response(c.input(), c.correlationId()))
        .build("McpToolCallRequest", UUID.fromString("80c63e13-14d1-46f3-8087-cf3608595707"));
    // Any other request, e.g. initialize, tools/list, the health check or the metadata of the resource
    HttpInboxRequest<Message> messageRequest = HttpInboxRequest
        .matching(_ -> true)
        .contentParser(Calls::message)
        .notStored()
        .process(MessageReceived, message, r -> r.body(), HttpInboxRequest.newEntity())
        .response(ReplyCreated, c -> response(c.input(), c.correlationId()))
        .build("McpMessageRequest", UUID.fromString("33b1bff1-6365-4db8-871c-d7ab39abe843"));
    // In the order they are matched in, as the first matching one takes a request
    this.inbox = HttpInbox.of(List.of(toolCallRequest, messageRequest));
  }

  /// The inbox of the MCP server's state machine, whose requests trigger events on the tool calls and the messages,
  /// which in turn trigger events on the requests to the application
  HttpInbox inbox() {
    return inbox;
  }

  /// The entity type of the tool calls
  EntityType toolCall() {
    return toolCall;
  }

  private Map<State, List<TransitionModel<?, ?>>> toolCallTransitions() {
    return Map.of(
        Begin, List.of(
            onEvent(ToolCallReceived).to(States.Calling)
                .assemble(c -> tuple(c.input(), tools.named(c.input().tool())))
                .when(d -> d.t2().isEmpty()).then(
                    rejected(),
                    d -> new Rejection(d.t1().id(), d.t1().tool(), "Unknown tool: " + d.t1().tool(), true)
                )
                .when(d -> d.t2().get().request(d.t1().arguments()) instanceof Validated.Invalid<?>).then(
                    rejected(),
                    d -> new Rejection(d.t1().id(), d.t1().tool(), d.t2().get().request(d.t1().arguments()).invalidReason(), false)
                )
                .otherwise(
                    // The access token is given the request to the application
                    onEvent(ToolRequestSent).to(States.Calling)
                        .assemble(c -> tuple(c.input(), tools.named(c.input().tool()).orElseThrow().request(c.input().arguments()).validValue()))
                        .trigger(toolRequest.requestDispatched()).with(d -> request(d.t1(), d.t2())).on(toolRequest).identifiedBy(newEntityId())
                        .output(d -> d.t1().t1()),
                    Tuple2::t1
                )
        ),
        States.Calling, List.of(
            onEvent(ToolResponseReceived).to(States.Completed)
                .assemble(c -> tuple(c.input(), c.log().one(ToolRequestSent).id()))
                .trigger(ReplyCreated).with(d -> toolResponseReply(d.t2(), d.t1())).on(Request).identifiedBy(entityIdFromSession())
                .output(d -> d.t1().t1()),
            onEvent(ToolRequestNotSent).to(States.NotSent).severity(Severity.Warning)
                .assemble(c -> c.log().one(ToolRequestSent).id())
                .trigger(ReplyCreated).with(id -> toolError(id, "The application couldn't be reached, so the request wasn't sent. The tool may be called again.")).on(Request).identifiedBy(entityIdFromSession())
                .output(),
            onEvent(ToolResponseMissing).to(States.Unknown).severity(Severity.Warning)
                .assemble(c -> c.log().one(ToolRequestSent).id())
                .trigger(ReplyCreated).with(id -> toolError(id, "The application didn't respond in time, so whether it processed the request is unknown.")).on(Request).identifiedBy(entityIdFromSession())
                .output()
        ),
        States.Completed, List.of(),
        States.Rejected, List.of(),
        States.NotSent, List.of(),
        States.Unknown, List.of()
    );
  }

  private TransitionModel<Rejection, Rejection> rejected() {
    return onEvent(ToolCallRejected).to(States.Rejected)
        .assembleInput()
        .trigger(ReplyCreated).with(Calls::rejectionReply).on(Request).identifiedBy(entityIdFromSession())
        .output(Tuple2::t1);
  }

  private Map<State, List<TransitionModel<?, ?>>> messageTransitions() {
    return Map.of(
        Begin, List.of(
            onEvent(MessageReceived).to(MessageStates.Answered)
                .assembleInput()
                .trigger(ReplyCreated).with(this::reply).on(Request).identifiedBy(entityIdFromSession())
                .output(Tuple2::t1)
        ),
        MessageStates.Answered, List.of()
    );
  }

  /// The request a tool call makes to the application, with the access token of the agent. It has no correlation id,
  /// as a retry, a call of its own, must be sent as the request it retries was, to be found to be a retry rather than a
  /// conflicting request. The application's correlation id of the request is kept from its response instead.
  private HttpRequest<byte[]> request(Call call, Tools.Request request) {
    var headers = Headers.builder()
        .add("Accept", "application/json");
    if (request.body() != null)
      headers.add("Content-Type", "application/json");
    if (call.authorization() != null)
      headers.add("Authorization", call.authorization());
    byte[] body = request.body() != null ? request.body().getBytes(UTF_8) : null;
    return HttpRequest.create(request.method(), URI.create(config.applicationUrl() + request.path()), headers.build(), body);
  }

  private static ToolResponse toolResponse(HttpResponse<String> response) {
    return new ToolResponse(
        response.statusCode(),
        response.reasonPhrase(),
        response.headers().firstValue("X-Correlation-Id").orElse(null),
        response.headers().firstValue("Content-Type").orElse(null),
        response.headers().firstValue("WWW-Authenticate").orElse(null),
        response.headers().firstValue("Location").orElse(null),
        response.body() != null ? response.body() : ""
    );
  }

  private static Validated<Call> call(HttpRequest<byte[]> request) {
    ObjectNode message = Protocol.message(request).orElseThrow();
    JsonNode params = message.path("params");
    return valid(new Call(message.get("id"), params.path("name").asString(), params.get("arguments"), request.headerValue("Authorization")));
  }

  private static Validated<Message> message(HttpRequest<byte[]> request) {
    return valid(new Message(
        request.method().name(),
        request.uri().getRawPath(),
        request.headerValue("Origin"),
        request.headerValue("MCP-Protocol-Version"),
        request.headerValue("Authorization") != null,
        request.body() != null ? new String(request.body(), UTF_8) : null
    ));
  }

  /// The reply to a message which isn't a tool call: a JSON-RPC response to a request, 202 Accepted to a notification
  /// or a response of the client, the health check, and the metadata of the resource. A message without an access token
  /// to a protected resource is answered with 401 and a challenge pointing to the metadata, so that the client gets a
  /// token before it calls a tool. The token itself is verified by the application, when a tool is called.
  private Reply reply(Message message) {
    if (message.path().equals("/health"))
      return message.method().equals("GET") ? Reply.text(200, "OK") : Reply.methodNotAllowed("GET");
    Optional<McpServer.ProtectedResource> resource = config.protectedResource();
    if (resource.isPresent() && ResourceMetadata.isPath(message.path()))
      return message.method().equals("GET")
          ? Reply.json(200, ResourceMetadata.of(resource.get(), service, tools.scopes()))
          : Reply.methodNotAllowed("GET");
    if (!message.path().equals(Protocol.Path))
      return Reply.text(404, "Not Found\n");
    if (!Protocol.isAllowed(message.origin(), config.allowedOrigins()))
      return Reply.text(403, "Forbidden\n");
    if (resource.isPresent() && !message.hasAuthorization())
      return Reply.unauthorized(ResourceMetadata.challenge(resource.get()));
    // The server opens no stream of messages to the client, and has no sessions to delete
    if (!message.method().equals(Method.POST.name()))
      return Reply.methodNotAllowed("POST");
    if (!Protocol.isSpoken(message.version()))
      return Reply.json(400, Protocol.error(null, Protocol.invalidRequest, "Unsupported protocol version: " + message.version()));
    Optional<ObjectNode> parsed = message.body() != null ? Protocol.message(message.body()) : Optional.empty();
    if (parsed.isEmpty())
      return Reply.json(400, Protocol.error(null, Protocol.parseError, "The body is not a JSON-RPC message"));
    ObjectNode request = parsed.get();
    JsonNode id = request.get("id");
    if (!request.has("method"))
      // A response of the client, to a request the server never sends
      return request.has("result") || request.has("error")
          ? Reply.accepted()
          : Reply.json(400, Protocol.error(id, Protocol.invalidRequest, "The message has no method"));
    if (id == null || id.isNull())
      // A notification, e.g. notifications/initialized
      return Reply.accepted();
    JsonNode params = request.path("params");
    return switch (request.path("method").asString("")) {
      case "initialize" -> Reply.json(Protocol.result(id, Protocol.initializeResult(params, service)));
      case "ping" -> Reply.json(Protocol.result(id, nodes.objectNode()));
      case "tools/list" -> {
        ObjectNode result = nodes.objectNode();
        result.set("tools", tools.definitions());
        yield Reply.json(Protocol.result(id, result));
      }
      case "tools/call" -> Reply.json(Protocol.error(id, Protocol.invalidParams, "The tool call has no name"));
      default -> Reply.json(Protocol.error(id, Protocol.methodNotFound, "Method not found: " + request.path("method").asString("")));
    };
  }

  private static Reply rejectionReply(Rejection rejection) {
    return rejection.unknownTool()
        ? Reply.json(Protocol.error(rejection.id(), Protocol.invalidParams, rejection.reason()))
        : Reply.json(Protocol.result(rejection.id(), Protocol.toolResult(rejection.reason(), null, true)));
  }

  private static Reply toolError(JsonNode id, String text) {
    return Reply.json(Protocol.result(id, Protocol.toolResult(text, null, true)));
  }

  /// The reply to a tool call with the application's response. A refusal of the access token is the response to the
  /// agent's request itself, with the challenge, so that the client gets a token, or one with more scope, pointing to
  /// the metadata of the resource, if the MCP server is a protected resource. Any other
  /// response is the result of the tool, an error if its status is 400 or more, with the body of a JSON object as the
  /// structured content. The text is the body, after the status line and the `Location`, if there is one, if the
  /// response is an error, has no body or has a location.
  private Reply toolResponseReply(JsonNode id, ToolResponse response) {
    String statusLine = response.statusLine();
    if ((response.status() == 401 || response.status() == 403) && response.wwwAuthenticate() != null) {
      String challenge = config.protectedResource()
          .map(resource -> ResourceMetadata.withMetadata(response.wwwAuthenticate(), resource))
          .orElse(response.wwwAuthenticate());
      var headers = List.of(
          new Headers.Field("Content-Type", "application/json"),
          new Headers.Field("WWW-Authenticate", challenge)
      );
      return new Reply(response.status(), headers, Protocol.result(id, Protocol.toolResult(statusLine, null, true)).toString());
    }
    boolean isError = response.status() >= 400;
    JsonNode structured = !isError && response.contentType() != null && response.contentType().contains("json")
        ? Protocol.message(response.body()).orElse(null)
        : null;
    var text = new StringBuilder();
    if (isError || response.body().isEmpty() || response.location() != null) {
      text.append(statusLine);
      if (response.location() != null)
        text.append("\nLocation: ").append(response.location());
      if (!response.body().isEmpty())
        text.append('\n');
    }
    text.append(response.body());
    return Reply.json(Protocol.result(id, Protocol.toolResult(text.toString(), structured, isError)));
  }

  private static HttpResponse<byte[]> response(Reply reply, String correlationId) {
    return new HttpResponse<>(
        reply.status(),
        reasonPhrase(reply.status()),
        Headers.of(reply.headers()).plus("X-Correlation-Id", correlationId),
        reply.body().isEmpty() ? null : reply.body().getBytes(UTF_8)
    );
  }

  private static String reasonPhrase(int status) {
    return switch (status) {
      case 200 -> "OK";
      case 202 -> "Accepted";
      case 400 -> "Bad Request";
      case 401 -> "Unauthorized";
      case 403 -> "Forbidden";
      case 404 -> "Not Found";
      case 405 -> "Method Not Allowed";
      default -> "Status " + status;
    };
  }

}
