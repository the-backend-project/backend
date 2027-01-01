package com.github.thxmasj.backend.mcp;

import static com.github.thxmasj.backend.core.EntityType.Begin;
import static com.github.thxmasj.backend.core.EntitySelector.entityIdFromSession;
import static com.github.thxmasj.backend.core.EntitySelector.idEvent;
import static com.github.thxmasj.backend.core.EntitySelector.newEntity;
import static com.github.thxmasj.backend.core.EntitySelector.newEntityId;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static com.github.thxmasj.backend.core.Tuples.tuple;
import static com.github.thxmasj.backend.core.Validated.valid;
import static com.github.thxmasj.backend.http.inbox.HttpInbox.Request;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.github.thxmasj.backend.http.inbox.AccessTokenVerifier;
import com.github.thxmasj.backend.http.inbox.PresentedToken;
import com.github.thxmasj.backend.http.inbox.Refused;
import com.github.thxmasj.backend.transport.inbox.Authorization;
import java.net.URLEncoder;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.function.BiFunction;
import java.util.function.Function;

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
/// request, `McpToolRequest`, and answers the agent with the application's response. Of a protected resource, the
/// access token of the agent is verified by the inbox, and the tool call first exchanges it for a token for the
/// application by an outbox request to the authorization server, `McpTokenExchange`, as the token is never passed on.
/// The application authorizes the request with the token it got as it authorizes any. The other messages, e.g.
/// `initialize` and `tools/list`, are entities of their own, `McpMessage`, answered at once.
///
/// The tool calls, the messages and their requests are entities of the session only. A protected resource stores when
/// it last asked each agent for a new token, in [TokenRefusals], and nothing else, and an MCP server which isn't one
/// stores nothing, so it runs without a database. The application stores the requests of the tool calls
/// and its responses in its own event log, as it stores any, and the MCP server's listener writes the outcomes of the
/// tool calls for the monitoring, without their data, so without the access tokens.
final class Calls {

  /// How long the authorization server may take to exchange a token, after which the tool call is answered as an error.
  /// The tool may be called again, as the request to the application wasn't sent.
  static final Duration exchangeTimeout = Duration.ofSeconds(5);
  /// The grant type and token type of the token exchange, RFC 8693 section 2.1 and 3
  private static final String tokenExchangeGrant = "urn:ietf:params:oauth:grant-type:token-exchange";
  private static final String accessTokenType = "urn:ietf:params:oauth:token-type:access_token";

  enum States implements State {
    Exchanging,
    Calling,
    Completed,
    Rejected,
    Refused,
    NotSent,
    Unknown
  }

  enum MessageStates implements State {
    Answered
  }

  /// A tool called
  ///
  /// @param id          the id of the JSON-RPC request, by which the response is matched to it
  /// @param tool        the name of the tool
  /// @param arguments   the arguments
  /// @param accessToken the access token of the call: the agent's when the call is received, which is exchanged, and
  ///                    the one for the application when its request is sent, or null for none
  /// @param agentToken  the claims of the agent's token, as the MCP server verified it once, when the call was
  ///                    received, so that the authorizer and the call agree on them, or null if it has no valid one
  record Call(JsonNode id, String tool, JsonNode arguments, String accessToken, AgentToken agentToken) {

    Call withAccessToken(String accessToken) {
      return new Call(id, tool, arguments, accessToken, agentToken);
    }

    /// The scopes of the agent's token, or none without a valid one
    List<String> agentScopes() {
      return agentToken != null ? agentToken.scopes() : List.of();
    }

    /// The scopes the agent's token has, followed by those of the scopes it lacks, for a challenge, so that the client,
    /// which asks for the scopes a challenge names, keeps those it has, rather than getting a token for each tool in
    /// turn
    List<String> agentScopesWith(List<String> scopes) {
      return java.util.stream.Stream.concat(agentScopes().stream(), scopes.stream()).distinct().toList();
    }

    /// Whether the agent's token lacks any of the scopes, so that another one of the agent's may have them
    boolean agentLacksAny(List<String> scopes) {
      return !agentScopes().containsAll(scopes);
    }

    /// The claims of the token, if it is the agent's token of the call, which the MCP server verified, as the
    /// authorizer of the call verifies it, so that the token is verified once
    Optional<AccessTokenVerifier.AccessToken> verified(String token) {
      return agentToken != null && token.equals(accessToken) ? Optional.of(agentToken.claims()) : Optional.empty();
    }

  }

  /// The claims of the agent's token of a call, as the MCP server verified it, of the data of the call
  ///
  /// @param jkt      the thumbprint of the key the token is bound to, or null for a bearer token
  /// @param issuedAt when the token was issued, or null if it doesn't say
  record AgentToken(String subject, String clientId, List<String> scopes, String jkt, Instant issuedAt) {

    AgentToken {
      scopes = scopes != null ? List.copyOf(scopes) : List.of();
    }

    static AgentToken of(AccessTokenVerifier.AccessToken claims) {
      return new AgentToken(claims.subject(), claims.clientId(), claims.scopes(), claims.jkt(), claims.issuedAt());
    }

    AccessTokenVerifier.AccessToken claims() {
      return new AccessTokenVerifier.AccessToken(subject, clientId, scopes, jkt, issuedAt);
    }

    /// The agent of the token, whose refusals are recorded. The client id is never null, as the verifier refuses a token
    /// without a `client_id`, so that the refusals of the clients of a user are told apart.
    TokenRefusals.Agent agent() {
      return new TokenRefusals.Agent(clientId, subject);
    }

  }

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

  /// The authorization server's response to the token exchange of a tool call
  ///
  /// @param accessToken      the token for the application, or null if there is none
  /// @param tokenType        the `token_type` of the token, e.g. `Bearer`, or null
  /// @param issuedTokenType  the `issued_token_type` of the token, RFC 8693 section 2.2.1, or null
  /// @param error            the error of a refusal, RFC 6749 section 5.2, e.g. `invalid_scope`, or null
  /// @param errorDescription the description of the error, or null
  record TokenResponse(int status, String accessToken, String tokenType, String issuedTokenType, String error, String errorDescription) {

    /// Whether the response has a token the MCP server can send the application as a bearer token: an access token of
    /// the `token_type` `Bearer`, as the token exchange asked for. A token bound to a key, e.g. of the type `DPoP`, or a
    /// token of another type than an access token, would be refused by the application.
    boolean hasBearerAccessToken() {
      return status / 100 == 2 && accessToken != null && "Bearer".equalsIgnoreCase(tokenType)
          && (issuedTokenType == null || issuedTokenType.equals(accessTokenType));
    }

    /// Why the token of a response with one can't be sent as a bearer token, or null if it can or there is none
    String unusableToken() {
      if (status / 100 != 2 || accessToken == null || hasBearerAccessToken())
        return null;
      if (!"Bearer".equalsIgnoreCase(tokenType))
        return "a token of the token_type " + tokenType + ", which isn't a bearer token";
      return "a token of the issued_token_type " + issuedTokenType + ", which isn't an access token";
    }

    /// Whether the authorization server may answer the exchange if it is sent again: it is unavailable, e.g. answering
    /// 503 from a proxy in front while it restarts, or limits the rate of the requests
    boolean isTemporary() {
      return status / 100 == 5 || status == 429;
    }

  }

  /// The agent's access token refused by the authorization server, answered as the inbox answers a refused token, with
  /// the challenge, so that the client gets another
  ///
  /// @param status    401 for a token which is invalid, e.g. revoked, or 403 for one without the scopes of the tool
  /// @param challenge the `WWW-Authenticate` of the answer, pointing to the metadata of the resource
  /// @param answer    what the authorization server answered: the status, and the error and its description, or null
  ///                  if the token lacks the scopes of the tool, which the MCP server refuses without an exchange
  /// @param agent     the agent of the token refused by the authorization server, whose refusal is recorded, or null
  ///                  if the token lacks the scopes of the tool
  record TokenRefusal(JsonNode id, int status, String challenge, String answer, TokenRefusals.Agent agent) {}

  /// The authorization server's refusal of the agent's token of a call with `invalid_grant`
  record InvalidGrant(Call call, TokenResponse response) {}

  /// A token exchange the authorization server didn't answer with a token the MCP server can send the application
  ///
  /// @param error         the error of the refusal, or null if the response had none
  /// @param description   the description of the error, or null
  /// @param unusableToken why the token issued can't be sent to the application, or null if none was issued
  record ExchangeFailure(JsonNode id, int status, String error, String description, String unusableToken) {

    /// The status, and the error and its description, if the response has them, for the event log
    String answer() {
      return agentAnswer() + (description != null ? ": " + description : "");
    }

    /// The status and the error, if the response has one, or why the token issued can't be sent, for the agent, without
    /// the description, which is the MCP server's, as a client of the authorization server, and may tell of its
    /// configuration, e.g. the audiences it may exchange tokens for
    String agentAnswer() {
      return status + (error != null ? " " + error : "") + (unusableToken != null ? ": issued " + unusableToken : "");
    }

  }

  /// A message which isn't a tool call
  ///
  /// @param origin  the `Origin` header, or null
  /// @param version the `MCP-Protocol-Version` header, or null
  /// @param body    the body, or null for none
  record Message(String method, String path, String origin, String version, String body) {}

  /// A tool call received. It is never an event of its own, as the transition takes one of its outcomes instead.
  static final EventType<Call, Void> ToolCallReceived = EventType.of(
      "Tool call received",
      UUID.fromString("de91a1b1-ddf9-4332-bb69-c4a7687cb18e"),
      DataType.json(Call.class),
      DataType.none()
  );
  /// The agent's access token of a tool call sent to the authorization server, to be exchanged for one for the
  /// application
  static final EventType<Call, Call> TokenExchangeRequested = EventType.of(
      "Token exchange requested",
      UUID.fromString("6f0f8d0a-2c3e-4b4f-9a7d-5e1c8b2a9f36"),
      DataType.json(Call.class)
  );
  /// The authorization server responded to the token exchange, with any status. It is never an event of its own, as the
  /// transition takes one of its outcomes instead.
  static final EventType<TokenResponse, TokenResponse> TokenResponseReceived = EventType.of(
      "Token response received",
      UUID.fromString("c4d1a7e2-8b3f-4e65-a019-7d2f6c8e3b54"),
      DataType.json(TokenResponse.class)
  );
  /// The agent's access token lacks scopes of the tool, as the MCP server verified it, so that it isn't exchanged, and
  /// the client is asked for one with them
  static final EventType<TokenRefusal, TokenRefusal> AccessTokenScopeInsufficient = EventType.of(
      "Access token scope insufficient",
      UUID.fromString("9b2e5f17-3d6a-4c08-b7e4-1a9c5d3f8e26"),
      DataType.json(TokenRefusal.class)
  );
  /// The authorization server refused the agent's access token with `invalid_grant`, which it answers of a token which
  /// is invalid, expired or revoked, but some authorization servers also of one their policy refuses, so that the
  /// refusals of the agent are looked up, to tell whether a new token was refused too. It is never an event of its own,
  /// as the transition takes one of its outcomes instead.
  static final EventType<InvalidGrant, InvalidGrant> InvalidGrantReceived = EventType.of(
      "Invalid grant received",
      UUID.fromString("9d4f7a2e-5c8b-4e13-a6f0-1b3e8d5c7a92"),
      DataType.json(InvalidGrant.class)
  );
  /// The authorization server refused the agent's access token, which the MCP server verified: it may have been revoked
  /// since it was issued, or the authorization server may not take it as one for the MCP server, as their
  /// configurations don't agree, which the answer tells
  static final EventType<TokenRefusal, TokenRefusal> AccessTokenRefused = EventType.of(
      "Access token refused",
      UUID.fromString("3f8a6d2c-1e7b-4c95-a046-8b2d5f9e1c73"),
      DataType.json(TokenRefusal.class)
  );
  /// The authorization server was unavailable for the token exchange, answering e.g. 503 or 429, so that it may
  /// answer it if the tool is called again
  static final EventType<ExchangeFailure, ExchangeFailure> AuthorizationServerUnavailable = EventType.of(
      "Authorization server unavailable",
      UUID.fromString("7e4c1b9a-5d2f-4a68-b3e7-0f9d6c2a8b15"),
      DataType.json(ExchangeFailure.class)
  );
  /// The authorization server refused the token exchange for the MCP server rather than the agent's token, e.g. as the
  /// MCP server isn't allowed to exchange tokens for the application, or its secret is wrong, or refused a new token of
  /// the agent with `invalid_grant` too, or issued a token which can't be sent as a bearer token, e.g. bound to a key by
  /// DPoP, which only the configuration can correct
  static final EventType<ExchangeFailure, ExchangeFailure> TokenExchangeFailed = EventType.of(
      "Token exchange failed",
      UUID.fromString("2d7a9c4e-6f1b-4a83-95e0-8c3b7f2d1a69"),
      DataType.json(ExchangeFailure.class)
  );
  /// The token exchange certainly wasn't sent, e.g. as the authorization server couldn't be reached
  static final EventType<Void, Void> TokenExchangeNotSent = EventType.of(
      "Token exchange not sent",
      UUID.fromString("e8b3c6d1-4a2f-4f97-8c15-3b6e9a1d7f42")
  );
  /// No response came in time to the token exchange
  static final EventType<Void, Void> TokenResponseMissing = EventType.of(
      "Token response missing",
      UUID.fromString("5a1f3e8c-9d4b-4b26-a7c3-6e2d8f1b9c05")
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
  private final AtMostOnce.NotStored<HttpRequest<String>> tokenExchange;
  private final HttpInbox inbox;

  /// @param forwarder the HTTP client the requests to the application and the authorization server are sent with
  /// @param verify    the claims of an access token of an agent, or empty if it is invalid or expired
  Calls(
      String service,
      McpServer.Config config,
      Tools tools,
      HttpClient forwarder,
      Function<String, Optional<AccessTokenVerifier.AccessToken>> verify
  ) {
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
    // Not stored either. Every response is told the tool call, which answers the agent by its status and error.
    this.tokenExchange = HttpOutbox.atMostOnce()
        .requestPayloadType(DataType.string())
        .responsePayloadType(DataType.json(TokenResponse.class))
        .forwarder(forwarder)
        .inflightTimeout(exchangeTimeout)
        .processType(toolCall)
        .onNotSent(TokenExchangeNotSent)
        .onMissingResponse(TokenResponseMissing)
        .contentParser(m -> valid(tokenResponse(m)))
        .onSuccess(TokenResponseReceived, HttpResponse::body)
        .isAccepted(_ -> true)
        .isRejected(_ -> false)
        .isRejectedByInvalidResponse(_ -> false)
        .notStored()
        .build("McpTokenExchange", UUID.fromString("0c6e2b9f-7d3a-4e51-8f24-9a1d5c7b3e80"));
    var toolCallRequest = HttpInboxRequest
        .matching(m -> Protocol.isToolCall(m, config.allowedOrigins()))
        .contentParser(request -> call(request, verify));
    // A request to the MCP endpoint which isn't a tool call, e.g. initialize or tools/list
    var messageRequest = HttpInboxRequest
        .matching(m -> m.uri().getRawPath().equals(Protocol.Path))
        .contentParser(Calls::message);
    config.protectedResource().ifPresent(resource -> {
      // The token of a tool call is verified once, by the content parser, as the call takes the scopes of it
      toolCallRequest.authorizer(authorizer(resource, call -> call::verified));
      messageRequest.authorizer(authorizer(resource, _ -> verify));
    });
    // Any other request, the health check, the metadata of the resource or one of no path of the server, which needs no
    // token
    var otherRequest = HttpInboxRequest
        .matching(_ -> true)
        .contentParser(Calls::message);
    // In the order they are matched in, as the first matching one takes a request
    this.inbox = HttpInbox.of(List.of(
        toolCallRequest
            .notStored()
            .process(ToolCallReceived, toolCall, r -> r.body(), HttpInboxRequest.newEntity())
            .response(ReplyCreated, c -> response(c.input(), c.correlationId()))
            .build("McpToolCallRequest", UUID.fromString("80c63e13-14d1-46f3-8087-cf3608595707")),
        messageRequest
            .notStored()
            .process(MessageReceived, message, r -> r.body(), HttpInboxRequest.newEntity())
            .response(ReplyCreated, c -> response(c.input(), c.correlationId()))
            .build("McpMessageRequest", UUID.fromString("33b1bff1-6365-4db8-871c-d7ab39abe843")),
        otherRequest
            .notStored()
            .process(MessageReceived, message, r -> r.body(), HttpInboxRequest.newEntity())
            .response(ReplyCreated, c -> response(c.input(), c.correlationId()))
            .build("McpOtherRequest", UUID.fromString("b7d4e1a8-2f6c-4930-8e5b-1c9a3d7f2e64"))
    ));
  }

  /// The authorizer of the requests to the MCP endpoint of a protected resource: a bearer token of the authorization
  /// server for the resource, as the authorization of MCP requires, refused as the inbox refuses one, with a challenge
  /// pointing to the metadata of the resource. What the token allows is up to the application.
  ///
  /// @param verify the claims of a token, of the content of the request, or empty if it is invalid or expired
  private static <T> BiFunction<HttpRequest<byte[]>, T, Authorization<Refused>> authorizer(
      McpServer.ProtectedResource resource,
      Function<T, Function<String, Optional<AccessTokenVerifier.AccessToken>>> verify
  ) {
    return (request, content) -> {
      BiFunction<HttpRequest<byte[]>, T, Authorization<Refused>> bearerToken =
          HttpInbox.bearerToken(verify.apply(content), null, (_, token) -> Optional.of(token.subject()));
      Authorization<Refused> authorization = bearerToken.apply(request, content);
      if (!(authorization instanceof Authorization.Refused<Refused>(Refused refused)) || refused.challenge() == null)
        return authorization;
      return Authorization.refused(new Refused(
          refused.statusCode(),
          ResourceMetadata.withMetadata(refused.challenge(), resource),
          refused.reason()
      ));
    };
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
                // A token without the scopes of the tool, as the MCP server verified it, is refused before it is exchanged,
                // so that the client gets one with them, rather than by the authorization server's answer: it may refuse
                // the exchange with another error than invalid_scope, or issue a token with fewer scopes, which RFC 6749
                // section 3.3 allows, which the application would refuse.
                .when(d -> d.t2().get().authorized() && d.t1().agentLacksAny(d.t2().get().scopes())).then(
                    accessTokenScopeInsufficient(),
                    d -> scopeRefusal(d.t1())
                )
                // The token of a call the application authorizes is exchanged for one for the application first. Only a
                // protected resource has authorized tools.
                .when(d -> d.t2().get().authorized()).then(tokenExchangeRequested(), Tuple2::t1)
                // Never with the agent's token, which is for the MCP server
                .otherwise(toolRequestSent(), d -> d.t1().withAccessToken(null))
        ),
        // Only a protected resource exchanges tokens, whose refusals are stored, so that an MCP server which isn't one
        // stores nothing, and runs without a database
        States.Exchanging, config.protectedResource().isPresent() ? exchangeTransitions() : List.of(),
        States.Calling, List.of(
            onEvent(ToolResponseReceived).to(States.Completed)
                .assemble(c -> tuple(c.input(), c.log().one(ToolRequestSent)))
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
        States.Refused, List.of(),
        States.NotSent, List.of(),
        States.Unknown, List.of()
    );
  }

  /// The transitions of a tool call exchanging the agent's token, on the authorization server's response or its
  /// absence
  private List<TransitionModel<?, ?>> exchangeTransitions() {
    return List.of(
        onEvent(TokenResponseReceived).to(States.Calling)
            .assemble(c -> tuple(c.input(), c.log().one(TokenExchangeRequested)))
            .when(d -> d.t1().hasBearerAccessToken()).then(
                // The request is sent with the token for the application, not the agent's
                toolRequestSent(),
                d -> d.t2().withAccessToken(d.t1().accessToken())
            )
            .when(d -> d.t1().isTemporary()).then(
                authorizationServerUnavailable(),
                d -> exchangeFailure(d.t2(), d.t1())
            )
            // An invalid_scope is a failure rather than a challenge: the agent's token has the scopes of the tool, or
            // it wouldn't have been exchanged, so the authorization server's policy refuses them, which another token
            // of the agent doesn't change, and the client would ask for one again and again.
            // The MCP server verified the token, but not whether it has been revoked, from which only a new token
            // recovers, so the client is asked for one if the authorization server says the token is invalid, with
            // invalid_token.
            // It isn't recorded, as the authorization server says the token is invalid, not its policy, so that the
            // challenge doesn't wait on the database.
            .when(d -> "invalid_token".equals(d.t1().error())).then(
                accessTokenRefused(),
                d -> tokenRefusal(d.t2(), d.t1())
            )
            // Or with invalid_grant, which RFC 6749 section 5.2 answers a grant with which is invalid, expired or
            // revoked, unless a new token was refused too, as some servers answer it of their policy too, e.g. of an
            // actor they don't allow.
            .when(d -> "invalid_grant".equals(d.t1().error())).then(
                invalidGrantReceived(),
                d -> new InvalidGrant(d.t2(), d.t1())
            )
            // Not for invalid_request, which RFC 8693 section 2.2.2 answers an invalid subject token with, but servers
            // also any request they don't take, e.g. of a client or an audience the configuration doesn't allow: the
            // MCP server can't tell them apart, another token wouldn't help, and the client would ask for one again
            // and again.
            .otherwise(
                tokenExchangeFailed(),
                d -> exchangeFailure(d.t2(), d.t1())
            ),
        onEvent(TokenExchangeNotSent).to(States.NotSent).severity(Severity.Warning)
            .assemble(c -> c.log().one(TokenExchangeRequested).id())
            .trigger(ReplyCreated).with(id -> toolError(id, "The authorization server couldn't be reached, so the request wasn't sent. The tool may be called again.")).on(Request).identifiedBy(entityIdFromSession())
            .output(),
        onEvent(TokenResponseMissing).to(States.NotSent).severity(Severity.Warning)
            .assemble(c -> c.log().one(TokenExchangeRequested).id())
            .trigger(ReplyCreated).with(id -> toolError(id, "The authorization server didn't respond in time, so the request wasn't sent. The tool may be called again.")).on(Request).identifiedBy(entityIdFromSession())
            .output()
    );
  }

  /// The agent's token of the call sent to the authorization server, to be exchanged for one for the application
  private TransitionModel<Call, Call> tokenExchangeRequested() {
    return onEvent(TokenExchangeRequested).to(States.Exchanging)
        .assembleInput()
        .trigger(tokenExchange.requestDispatched()).with(this::exchangeRequest).on(tokenExchange).identifiedBy(newEntityId())
        .output(Tuple2::t1);
  }

  /// The request of the call sent to the application, with the access token of the call, if it has one
  private TransitionModel<Call, Call> toolRequestSent() {
    return onEvent(ToolRequestSent).to(States.Calling)
        .assemble(c -> tuple(c.input(), tools.named(c.input().tool()).orElseThrow().request(c.input().arguments()).validValue()))
        .trigger(toolRequest.requestDispatched()).with(d -> request(d.t1(), d.t2())).on(toolRequest).identifiedBy(newEntityId())
        .output(d -> d.t1().t1());
  }

  private TransitionModel<TokenRefusal, TokenRefusal> accessTokenScopeInsufficient() {
    return onEvent(AccessTokenScopeInsufficient).to(States.Refused)
        .assembleInput()
        .trigger(ReplyCreated).with(Calls::refusalReply).on(Request).identifiedBy(entityIdFromSession())
        .output(Tuple2::t1);
  }

  private TransitionModel<TokenRefusal, TokenRefusal> accessTokenRefused() {
    return onEvent(AccessTokenRefused).to(States.Refused).severity(Severity.Warning)
        .assembleInput()
        .trigger(ReplyCreated).with(Calls::refusalReply).on(Request).identifiedBy(entityIdFromSession())
        .output(Tuple2::t1);
  }

  /// The client asked for a new token as the authorization server answered invalid_grant, which is recorded, so that a
  /// refusal of the new one too is told apart
  private TransitionModel<TokenRefusal, TokenRefusal> accessTokenRefusedRecorded() {
    return onEvent(AccessTokenRefused).to(States.Refused).severity(Severity.Warning)
        .assembleInput()
        .trigger(ReplyCreated).with(Calls::refusalReply).on(Request).identifiedBy(entityIdFromSession())
        .trigger(TokenRefusals.TokenRefused).with(d -> d.t1().agent()).on(TokenRefusals.entityType)
            .identifiedBy(d -> idEvent(TokenRefusals.AgentClaimed, d.t1().agent().id(), newEntity()))
        .output(d -> d.t1().t1());
  }

  /// The client is asked for a new token, unless it was asked for one before, within the window, and the token refused
  /// was issued since, as a new token was refused too, so that the authorization server's policy refuses the agent's
  /// tokens, and the client would get a new one again and again
  private TransitionModel<InvalidGrant, InvalidGrant> invalidGrantReceived() {
    return onEvent(InvalidGrantReceived).to(States.Refused)
        .assemble(c -> tuple(c.input(), c.timestamp().toInstant()))
        .trigger(TokenRefusals.TokenRefusalsLookedUp).on(TokenRefusals.entityType)
            .identifiedBy(d -> idEvent(TokenRefusals.AgentClaimed, d.t1().call().agentToken().agent().id()))
        .when(d -> d.t2().isAccepted() && d.t2().accepted().event().getUnmarshalledData()
            .newTokenRefused(d.t1().t1().call().agentToken().issuedAt(), d.t1().t2())).then(
            tokenExchangeFailed(),
            d -> exchangeFailure(d.t1().t1().call(), d.t1().t1().response())
        )
        .otherwise(
            accessTokenRefusedRecorded(),
            d -> tokenRefusal(d.t1().t1().call(), d.t1().t1().response())
        );
  }

  private TransitionModel<ExchangeFailure, ExchangeFailure> authorizationServerUnavailable() {
    return onEvent(AuthorizationServerUnavailable).to(States.NotSent).severity(Severity.Warning)
        .assembleInput()
        .trigger(ReplyCreated).with(failure -> toolError(
            failure.id(),
            "The authorization server was unavailable, so the request wasn't sent. The tool may be called again. It answered " + failure.agentAnswer() + "."
        )).on(Request).identifiedBy(entityIdFromSession())
        .output(Tuple2::t1);
  }

  private TransitionModel<ExchangeFailure, ExchangeFailure> tokenExchangeFailed() {
    return onEvent(TokenExchangeFailed).to(States.NotSent).severity(Severity.Error)
        .assembleInput()
        .trigger(ReplyCreated).with(failure -> toolError(
            failure.id(),
            "The MCP server couldn't get an access token for the application, so the request wasn't sent: the authorization server answered "
                + failure.agentAnswer() + "."
        )).on(Request).identifiedBy(entityIdFromSession())
        .output(Tuple2::t1);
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

  /// The token exchange of a call at the token endpoint of the authorization server (RFC 8693 section 2.1), for a token
  /// for the application with the scopes of the tool, authenticated with the MCP server's secret. Of a tool which names
  /// none, it asks for no scope, so that the token gets all those of the agent's, as the identity provider gives it. RFC
  /// 8693 leaves the scope of an exchange without one to the authorization server, but asking for the agent's scopes
  /// would be refused for those which aren't of the application, e.g. of OpenID Connect or of the MCP server.
  private HttpRequest<String> exchangeRequest(Call call) {
    McpServer.TokenExchange exchange = config.protectedResource().orElseThrow().tokenExchange();
    var form = new StringBuilder()
        .append("grant_type=").append(formValue(tokenExchangeGrant))
        .append("&subject_token=").append(formValue(call.accessToken()))
        .append("&subject_token_type=").append(formValue(accessTokenType))
        .append("&requested_token_type=").append(formValue(accessTokenType))
        .append("&audience=").append(formValue(exchange.audience()));
    List<String> scopes = tools.named(call.tool()).orElseThrow().scopes();
    if (!scopes.isEmpty())
      form.append("&scope=").append(formValue(String.join(" ", scopes)));
    // RFC 6749 section 2.3.1: the client id and secret are form-encoded before they are put together
    String credentials = formValue(exchange.clientId()) + ":" + formValue(exchange.clientSecret());
    var headers = Headers.builder()
        .add("Content-Type", "application/x-www-form-urlencoded")
        .add("Accept", "application/json")
        .add("Authorization", "Basic " + Base64.getEncoder().encodeToString(credentials.getBytes(UTF_8)));
    return HttpRequest.create(Method.POST, exchange.tokenEndpoint(), headers.build(), form.toString());
  }

  private static String formValue(String value) {
    return URLEncoder.encode(value, UTF_8);
  }

  /// The response of the authorization server to a token exchange: the token, or the error, of a body of JSON, which a
  /// response of a proxy in front may not have
  private static TokenResponse tokenResponse(HttpResponse<byte[]> response) {
    Optional<ObjectNode> body = response.body() != null ? Protocol.message(new String(response.body(), UTF_8)) : Optional.empty();
    return new TokenResponse(
        response.statusCode(),
        body.map(b -> b.path("access_token").asString(null)).orElse(null),
        body.map(b -> b.path("token_type").asString(null)).orElse(null),
        body.map(b -> b.path("issued_token_type").asString(null)).orElse(null),
        body.map(b -> b.path("error").asString(null)).orElse(null),
        body.map(b -> b.path("error_description").asString(null)).orElse(null)
    );
  }

  private static ExchangeFailure exchangeFailure(Call call, TokenResponse response) {
    String unusable = response.unusableToken();
    return new ExchangeFailure(call.id(), response.status(), response.error(), response.errorDescription(), unusable);
  }

  /// The refusal of the agent's token of a call without the scopes of the tool, naming those of the agent's token too
  /// (see [Call#agentScopesWith]), as the inbox refuses a token without a scope, with 403 and the challenge pointing to the metadata of the resource, so that the client gets one with them,
  /// as the authorization of MCP describes
  private TokenRefusal scopeRefusal(Call call) {
    String challenge = HttpInbox.bearerChallenge(
        null,
        "insufficient_scope",
        "The access token lacks the scopes of the tool",
        String.join(" ", call.agentScopesWith(tools.named(call.tool()).orElseThrow().scopes()))
    );
    return new TokenRefusal(call.id(), 403, ResourceMetadata.withMetadata(challenge, config.protectedResource().orElseThrow()), null, null);
  }

  /// The refusal of the agent's token of a call as invalid, as the inbox refuses an invalid token, with 401 and the
  /// challenge pointing to the metadata of the resource, so that the client gets another
  private TokenRefusal tokenRefusal(Call call, TokenResponse response) {
    String challenge = HttpInbox.bearerChallenge(null, "invalid_token", "The access token was refused by the authorization server", null);
    return new TokenRefusal(
        call.id(),
        401,
        ResourceMetadata.withMetadata(challenge, config.protectedResource().orElseThrow()),
        exchangeFailure(call, response).answer(),
        call.agentToken().agent()
    );
  }

  private static Reply refusalReply(TokenRefusal refusal) {
    return challengeReply(refusal.id(), refusal.status(), refusal.challenge(), refusal.status() == 403 ? "403 Forbidden" : "401 Unauthorized");
  }

  /// The request a tool call makes to the application, with the access token of the call, if it has one. It has no correlation id,
  /// as a retry, a call of its own, must be sent as the request it retries was, to be found to be a retry rather than a
  /// conflicting request. The application's correlation id of the request is kept from its response instead.
  private HttpRequest<byte[]> request(Call call, Tools.Request request) {
    var headers = Headers.builder()
        .add("Accept", "application/json");
    if (request.body() != null)
      headers.add("Content-Type", "application/json");
    if (call.accessToken() != null)
      headers.add("Authorization", "Bearer " + call.accessToken());
    byte[] body = request.body() != null ? request.body().getBytes(UTF_8) : null;
    return HttpRequest.create(request.method(), URI.create(config.applicationUrl() + request.path()), headers.build(), body);
  }

  static ToolResponse toolResponse(HttpResponse<String> response) {
    return new ToolResponse(
        response.statusCode(),
        response.reasonPhrase(),
        response.headers().firstValue("X-Correlation-Id").orElse(null),
        response.headers().firstValue("Content-Type").orElse(null),
        // Of every line, as a challenge may be sent on a line of its own (RFC 9110 section 5.3)
        response.headers().allValues("WWW-Authenticate").isEmpty() ? null : String.join(", ", response.headers().allValues("WWW-Authenticate")),
        response.headers().firstValue("Location").orElse(null),
        response.body() != null ? response.body() : ""
    );
  }

  private static Validated<Call> call(HttpRequest<byte[]> request, Function<String, Optional<AccessTokenVerifier.AccessToken>> verify) {
    ObjectNode message = Protocol.message(request).orElseThrow();
    JsonNode params = message.path("params");
    String token = PresentedToken.of(request).filter(t -> t.scheme() == PresentedToken.Scheme.Bearer).map(PresentedToken::token).orElse(null);
    AgentToken claims = token != null ? verify.apply(token).map(AgentToken::of).orElse(null) : null;
    return valid(new Call(message.get("id"), params.path("name").asString(), params.get("arguments"), token, claims));
  }

  private static Validated<Message> message(HttpRequest<byte[]> request) {
    return valid(new Message(
        request.method().name(),
        request.uri().getRawPath(),
        request.headerValue("Origin"),
        request.headerValue("MCP-Protocol-Version"),
        request.body() != null ? new String(request.body(), UTF_8) : null
    ));
  }

  /// The reply to a message which isn't a tool call: a JSON-RPC response to a request, 202 Accepted to a notification
  /// or a response of the client, the health check, and the metadata of the resource. Of a protected resource, the inbox
  /// has refused a message to the MCP endpoint without a valid access token before, with 401 and a challenge pointing
  /// to the metadata, so that the client gets a token before it calls a tool.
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

  /// The answer to a tool call refused for its access token: the status and the challenge of the refusal, so that the
  /// client gets a token, with the result of the tool an error
  private static Reply challengeReply(JsonNode id, int status, String challenge, String text) {
    var headers = List.of(
        new Headers.Field("Content-Type", "application/json"),
        new Headers.Field("WWW-Authenticate", challenge)
    );
    return new Reply(status, headers, Protocol.result(id, Protocol.toolResult(text, null, true)).toString());
  }

  private static Reply toolError(JsonNode id, String text) {
    return Reply.json(Protocol.result(id, Protocol.toolResult(text, null, true)));
  }

  /// The reply to a tool call with the application's response. Of a protected resource, a refusal of the token for
  /// lack of scope, 403 with the error `insufficient_scope` in a `Bearer` challenge, of a tool which names no scopes, is
  /// the response to the agent's request itself, with the `Bearer` challenge only, naming the scopes of the agent's
  /// token too (see [Call#agentScopesWith]), pointing to the metadata of the
  /// resource, so that the client gets a token with more scope, as the token exchanged has all the scopes of the agent's,
  /// if the challenge names scopes the agent's token lacks. If it has them, they don't reach the application's, so another token wouldn't help. Of a tool which names scopes, the
  /// token exchanged has those only, whatever the agent's has, so another token of the agent doesn't change it. Any other
  /// response is the result of the tool, an error if its status is 400 or more, with the body of a JSON object as the
  /// structured content, also another refusal of the token, which the agent can't correct, as the token is the MCP
  /// server's. The text is the body, after the status line and the `Location`, if there is one, if the
  /// response is an error, has no body or has a location.
  private Reply toolResponseReply(Call call, ToolResponse response) {
    JsonNode id = call.id();
    String statusLine = response.statusLine();
    Optional<ResourceMetadata.BearerChallenge> bearer = response.wwwAuthenticate() != null
        ? ResourceMetadata.BearerChallenge.of(response.wwwAuthenticate())
        : Optional.empty();
    if (config.protectedResource().isPresent()
        && tools.named(call.tool()).orElseThrow().scopes().isEmpty()
        && response.status() == 403
        && bearer.isPresent()
        && bearer.get().parameter("error").filter("insufficient_scope"::equals).isPresent()
        && !bearer.get().scopes().isEmpty()
        && call.agentLacksAny(bearer.get().scopes())) {
      String challenge = bearer.get()
          .withScopes(call.agentScopesWith(bearer.get().scopes()))
          .withMetadata(config.protectedResource().get());
      return challengeReply(id, response.status(), challenge, statusLine);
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
