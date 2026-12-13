package com.github.thxmasj.backend.http.inbox;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EntitySelector;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EntityTypeGroup;
import com.github.thxmasj.backend.core.EventReference;
import com.github.thxmasj.backend.core.EventTrigger;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.IndexEntityType;
import com.github.thxmasj.backend.core.State;
import com.github.thxmasj.backend.core.Tuples.Tuple2;
import com.github.thxmasj.backend.core.Tuples.Tuple3;
import com.github.thxmasj.backend.core.Validated;
import com.github.thxmasj.backend.http.HttpDataType;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpResponse;
import com.github.thxmasj.backend.transport.inbox.Authorization;
import com.github.thxmasj.backend.transport.inbox.MessageId;
import com.github.thxmasj.backend.transport.inbox.ReplyEventType;
import com.github.thxmasj.backend.transport.inbox.RoutedRequest;
import java.util.List;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;

/// The HTTP inbox of an application: the [HttpInboxRequest]s it receives, and its `RequestRouting` entity type routing
/// a received request to the inbox request matching it. The inbox is created from the requests with [#of(List)], and
/// gives the entity types to create the state machine with. The state machine runs them with the entity types of the
/// application the requests trigger events on, and so on:
///
/// ```java
/// HttpInbox inbox = HttpInbox.of(List.of(PlaceOrder));
/// StateMachine stateMachine = new StateMachine(inbox.entityTypes(), dataSource, schemaName);
/// HttpServer.Listening server = new NettyHttpServer(stateMachine, inbox).listen(port);
/// ```
public interface HttpInbox {

  /// Any inbox request, which an application responds to by triggering a reply event type, such as
  /// [#RequestCompleted] or a [ResponseEventType] of its own, on it, identified by the session, without knowing which
  /// inbox request it is:
  ///
  /// ```java
  /// .trigger(RequestCompleted).with(d -> tuple("Done", d)).on(HttpInbox.Request).identifiedBy(entityIdFromSession())
  /// ```
  EntityTypeGroup Request = EntityTypeGroup.of(
      "Request",
      UUID.fromString("0f3b6e2a-9c41-4d7e-8a15-6b2f9d4c3e71"),
      entityType -> entityType instanceof HttpInboxRequest<?>
  );

  EventType<HttpRequest<byte[]>, Void> RequestReceived = HttpInboxEventTypes.INSTANCE.requestReceived();

  /// The request is routed to the inbox request matching it
  EventType<HttpRequest<byte[]>, HttpRequest<byte[]>> RequestRouted = HttpInboxEventTypes.INSTANCE.requestRouted();
  EventType<HttpRequest<byte[]>, Void> RollbackRequestReceived = HttpInboxEventTypes.INSTANCE.rollbackRequestReceived();
  /// A valid request of an inbox request with `deduplicateOn`, whose message id is claimed before it is dispatched. It
  /// is never stored, as one of the outcomes of the claim always is.
  EventType<RoutedRequest<HttpRequest<byte[]>, ?>, Void> RequestValidated = HttpInboxEventTypes.INSTANCE.requestValidated();
  EventType<RoutedRequest<HttpRequest<byte[]>, ?>, Void> RequestDispatched = HttpInboxEventTypes.INSTANCE.requestDispatched();
  EventType<Tuple3<String, UUID, HttpRequest<byte[]>>, HttpRequest<byte[]>> RequestRejected = HttpInboxEventTypes.INSTANCE.requestRejected();
  EventType<Tuple2<HttpRequest<byte[]>, HttpResponse<byte[]>>, HttpRequest<byte[]>> DuplicateRequestRejected = HttpInboxEventTypes.INSTANCE.duplicateRequestRejected();
  EventType<Tuple2<RoutedRequest<HttpRequest<byte[]>, ?>, EventReference>, Tuple2<HttpRequest<byte[]>, EventReference>> RequestAccepted = HttpInboxEventTypes.INSTANCE.requestAccepted();
  EventType<Tuple3<String, RoutedRequest<HttpRequest<byte[]>, ?>, EventReference>, HttpRequest<byte[]>> RollbackRequestAccepted = HttpInboxEventTypes.INSTANCE.rollbackRequestAccepted();
  ReplyEventType<Tuple2<String, EventReference>, HttpResponse<byte[]>> RequestCompleted = HttpInboxEventTypes.INSTANCE.requestCompleted();
  ReplyEventType<Tuple2<String, EventReference>, HttpResponse<byte[]>> RollbackRequestCompleted = HttpInboxEventTypes.INSTANCE.rollbackRequestCompleted();
  EventType<HttpResponse<byte[]>, HttpResponse<byte[]>> DuplicatedRequestCompleted = HttpInboxEventTypes.INSTANCE.duplicatedRequestCompleted();
  ReplyEventType<Tuple2<String, EventReference>, HttpResponse<byte[]>> InvalidRequestCompleted = HttpInboxEventTypes.INSTANCE.invalidRequestCompleted();
  ReplyEventType<Tuple2<String, EventReference>, HttpResponse<byte[]>> FailedRequestCompleted = HttpInboxEventTypes.INSTANCE.failedRequestCompleted();
  EventType<HttpResponse<byte[]>, HttpResponse<byte[]>> RejectedRequestCompleted = HttpInboxEventTypes.INSTANCE.rejectedRequestCompleted();
  EventType<String, Void> RequestRejectedAsUnroutable = EventType.of(
      "Request rejected as unroutable",
      UUID.fromString("9b6a57f8-8d3b-46b4-aeef-d8864f19fe13"),
      DataType.string(),
      DataType.none()
  );
  /// The request's body, message id or entity id is invalid
  EventType<String, HttpResponse<byte[]>> RequestRejectedAsInvalid = HttpInboxEventTypes.INSTANCE.requestRejectedAsInvalid();
  EventType<Refused, HttpResponse<byte[]>> RequestRejectedAsUnauthorized = HttpInboxEventTypes.INSTANCE.requestRejectedAsUnauthorized();
  EventType<HttpResponse<byte[]>, HttpResponse<byte[]>> ResponseCreated = EventType.of(
      "Response created",
      UUID.fromString("2387a6a5-a483-428d-839f-26b5fe485247"),
      HttpDataType.forResponse(),
      HttpDataType.forResponse()
  );
  EventType<String, HttpResponse<byte[]>> BadRequestResponseCreated = EventType.of(
      "Bad request response created",
      UUID.fromString("a8225270-6a22-4f1f-ae17-5b5519d46df1"),
      DataType.string(),
      HttpDataType.forResponse()
  );
  /// The entity of the application an accepted request triggered its event on, indexed by the entity id of the
  /// request, so that the requests of an entity are found by its entity id, like the outbox requests of an entity
  EventType<UUID, UUID> ProcessReferenced = IndexEntityType.referenceEventType(
      "Process referenced",
      UUID.fromString("b8d2f4e6-3a1c-4e7b-9f05-6c8a2d4e1b39")
  );
  /// The entities of the application the requests triggered their events on, by the entity id of the request
  IndexEntityType Index = IndexEntityType.of(
      "RequestIndex",
      UUID.fromString("e1a7c3d9-5b2f-4a86-8c4e-0d9f6b3a7e52"),
      ProcessReferenced
  );

  /// The inbox of the requests. It asks for no transitions, so that it may be a constant declared before the entity
  /// types the requests trigger events on and what their transitions refer to.
  ///
  /// Every inbox request is checked to take the responses its own processes may give, when the entity types of the
  /// inbox are first asked for, e.g. by the state machine. From the event of each process,
  /// the transitions taken on it in any state, with all the transitions they may choose, and the transitions of the
  /// events they trigger at once on other entities, in the same session, are followed. The event types they trigger on
  /// [#Request] must be [#RequestCompleted], [#InvalidRequestCompleted], [#FailedRequestCompleted] or one the request
  /// has a `response` for. Delayed and conditional triggers and actions, e.g. outbox requests, are not followed, as
  /// what they lead to is calculated later, so a response given that way is checked only when it is given.
  ///
  static HttpInbox of(List<HttpInboxRequest<?>> requests) {
    return InboxEntityTypes.of(requests);
  }

  /// The entity type routing every request received to the inbox request matching it, and answering it with the
  /// response the inbox request gives it. A request matching no inbox request is answered with 400 Bad Request.
  EntityType requestRouting();

  /// The requests the inbox receives
  List<HttpInboxRequest<?>> requests();

  /// The entity types of the inbox, [#requestRouting()], the inbox requests, the `MessageIds` of the transport inbox and [#Index], to create the
  /// state machine with. It also runs the entity types of the application the inbox requests trigger events on.
  ///
  /// @throws IllegalArgumentException if an inbox request doesn't take a response its processes may give, which is
  ///                                  checked the first time they are asked for (see [#of(List)])
  List<EntityType> entityTypes();

  /// Triggers a received request on a new entity of [#requestRouting()]. The correlation id of the events it triggers
  /// is taken from the request header `X-Correlation-Id`, or the one given by [#correlationIdHeader(String)]. A request
  /// without the header gets a generated correlation id prefixed with `SYS-`.
  EventTrigger.Immediate<HttpRequest<byte[]>, HttpRequest<byte[]>, ?> trigger();

  /// Returns the inbox with the correlation id of a request taken from the given header, e.g. `CorrelationId`, instead
  /// of `X-Correlation-Id`. The returned inbox has the same entity types, so a state machine created with the entity
  /// types of either runs both.
  HttpInbox correlationIdHeader(String correlationIdHeader);

  static <T> Function<HttpRequest<byte[]>, Validated<T>> jsonParser(Class<T> contentType) {
    return new JsonRequestValidator<>(contentType, true);
  }

  static <T> Function<HttpRequest<byte[]>, Validated<T>> jsonParser(Class<T> contentType, boolean validate) {
    return new JsonRequestValidator<>(contentType, validate);
  }

  /// An authorizer for requests requiring a bearer token, RFC 6750, verified by the verifier and with the given scopes.
  /// The authorized subject is the `sub` of the token. A request is refused as section 3 of RFC 6750 says: with 401
  /// and the challenge `Bearer` if it has no bearer token, with 401 and the error `invalid_token` if the token is
  /// invalid or expired, and with 403 and the error `insufficient_scope` if the token lacks one of the scopes.
  static <T> BiFunction<HttpRequest<byte[]>, T, Authorization<Refused>> bearerToken(AccessTokenVerifier verifier, String... requiredScopes) {
    return bearerToken(verifier::verify, null, (_, token) -> java.util.Optional.of(token.subject()), requiredScopes);
  }

  /// An authorizer for requests requiring a bearer token, RFC 6750, as [#bearerToken(AccessTokenVerifier, String...)],
  /// with the token verified by the function, e.g. with the keys of an issuer the application is, the subject chosen
  /// by the function, and the realm, if not null, in the challenge.
  ///
  /// @param verify  the claims of a token, or empty if it is invalid or expired
  /// @param realm   the realm of the challenge, or null for none
  /// @param subject the subject the request is authorized for, of the token and its claims, or empty to refuse the
  ///                token as invalid, e.g. as it is not of a user
  static <T> BiFunction<HttpRequest<byte[]>, T, Authorization<Refused>> bearerToken(
      Function<String, java.util.Optional<AccessTokenVerifier.AccessToken>> verify,
      String realm,
      BiFunction<String, AccessTokenVerifier.AccessToken, java.util.Optional<String>> subject,
      String... requiredScopes
  ) {
    return (request, _) -> {
      List<String> authorizations = request.headerValues("Authorization");
      if (authorizations.isEmpty())
        return Authorization.refused(new Refused(401, bearerChallenge(realm, null, null, null), "Authorization header missing"));
      // A request with several Authorization headers is malformed (RFC 6750 section 3.1), and a proxy in front may
      // have checked another one than the first
      if (authorizations.size() > 1)
        return bearerRefusal(400, realm, "invalid_request", "Several Authorization headers", null);
      String authorization = authorizations.getFirst();
      if (!authorization.regionMatches(true, 0, "Bearer ", 0, 7))
        return Authorization.refused(new Refused(401, bearerChallenge(realm, null, null, null), "Authorization token is not of type Bearer"));
      String token = authorization.substring(7).trim();
      var claims = verify.apply(token);
      var authorized = claims.flatMap(c -> subject.apply(token, c));
      if (authorized.isEmpty())
        return bearerRefusal(401, realm, "invalid_token", "Bearer token is invalid or expired", null);
      for (String requiredScope : requiredScopes) {
        if (!claims.get().scopes().contains(requiredScope))
          return bearerRefusal(403, realm, "insufficient_scope", "Bearer token lacks the scope " + requiredScope, String.join(" ", requiredScopes));
      }
      return Authorizations.authorized(authorized.get());
    };
  }

  private static Authorization<Refused> bearerRefusal(int statusCode, String realm, String error, String description, String scope) {
    return Authorization.refused(new Refused(statusCode, bearerChallenge(realm, error, description, scope), description));
  }

  /// The challenge of RFC 6750 section 3, of a `WWW-Authenticate` header
  ///
  /// @param realm       the realm, or null for none
  /// @param error       the error, e.g. `invalid_token`, or null for a request without a token
  /// @param description the description of the error
  /// @param scope       the scope required, for `insufficient_scope`, or null
  static String bearerChallenge(String realm, String error, String description, String scope) {
    var parameters = new java.util.ArrayList<String>();
    if (realm != null)
      parameters.add("realm=\"" + realm + "\"");
    if (error != null) {
      parameters.add("error=\"" + error + "\"");
      parameters.add("error_description=\"" + description + "\"");
    }
    if (scope != null)
      parameters.add("scope=\"" + scope + "\"");
    return parameters.isEmpty() ? "Bearer" : "Bearer " + String.join(", ", parameters);
  }


  enum States implements State {
    Routed,
    Completed,
    Rejected,
    RollingBack,
    RolledBack,
    Dispatched,
    RejectedRollbackFromCompleted,
    RejectedRollbackFromDispatched
  }


}
