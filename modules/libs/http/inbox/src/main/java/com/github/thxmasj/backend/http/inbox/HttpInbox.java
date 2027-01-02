package com.github.thxmasj.backend.http.inbox;

import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EntityTypeGroup;
import com.github.thxmasj.backend.core.EventReference;
import com.github.thxmasj.backend.core.EventTrigger;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.Tuples.Tuple2;
import com.github.thxmasj.backend.core.Tuples.Tuple3;
import com.github.thxmasj.backend.core.Validated;
import com.github.thxmasj.backend.core.database.DatabaseWakeup;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpResponse;
import com.github.thxmasj.backend.transport.inbox.Authorization;
import com.github.thxmasj.backend.transport.inbox.Authorizer;
import com.github.thxmasj.backend.transport.inbox.ReplyEventType;
import com.github.thxmasj.backend.transport.inbox.RoutedRequest;
import com.github.thxmasj.backend.http.inbox.PresentedToken.Scheme;
import java.time.Duration;
import java.util.List;
import java.util.Set;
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
  EventType<String, Void> RequestRejectedAsUnroutable = HttpInboxEventTypes.INSTANCE.requestRejectedAsUnroutable();
  /// The request's body, message id or entity id is invalid
  EventType<String, HttpResponse<byte[]>> RequestRejectedAsInvalid = HttpInboxEventTypes.INSTANCE.requestRejectedAsInvalid();
  EventType<Refused, HttpResponse<byte[]>> RequestRejectedAsUnauthorized = HttpInboxEventTypes.INSTANCE.requestRejectedAsUnauthorized();
  /// A valid request authorized by a credential which may be used once, e.g. a DPoP proof, whose id is claimed before
  /// it is dispatched. It is never stored, as one of the outcomes of the claim always is.
  EventType<?, Void> RequestAuthorizedOnce = HttpInboxEventTypes.INSTANCE.requestAuthorizedOnce();
  /// The credential the request is authorized by, e.g. a DPoP proof, was used before, so it may have been stolen
  EventType<Refused, HttpResponse<byte[]>> RequestRejectedAsReplayed = HttpInboxEventTypes.INSTANCE.requestRejectedAsReplayed();
  EventType<HttpResponse<byte[]>, HttpResponse<byte[]>> ResponseCreated = HttpInboxEventTypes.INSTANCE.responseCreated();
  EventType<String, HttpResponse<byte[]>> BadRequestResponseCreated = HttpInboxEventTypes.INSTANCE.badRequestResponseCreated();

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

  /// The entity types of the inbox, [#requestRouting()] and the inbox requests, to create the state machine with. It
  /// also runs the entity types the inbox requests trigger events on: those of the application, and the `MessageIds`
  /// and `Index` of the transport inbox if an inbox request claims a message id or a one-time id, or is stored.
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

  /// Returns the inbox with one more inbox request, `OpenApiRequest`, answering `GET` requests of the path, e.g.
  /// `/openapi.json`, with an OpenAPI 3.1 description of the requests of this inbox, as JSON. The description has an
  /// operation for every inbox request with a [HttpInboxRequest#description()], with the name of the request as its
  /// `operationId`, the parameters of its path, and the JSON Schema of its content as its request body (see
  /// [RequestDescription.Content.Json#schema()]), and one for its rollback, `Rollback` and the name. A request without
  /// a description, e.g. one matched by a predicate, is left out, and an operation has only a `default` response, as a
  /// response is created by a function, which doesn't say what it gives.
  ///
  /// `OpenApiRequest` is matched before the requests of this inbox, so it takes the requests of the path, and it is
  /// not stored: it triggers `OpenAPI description requested` on an entity of the session only, which responds with
  /// `OpenAPI description served`, so serving the description needs no database. It has no description of its own, as
  /// it isn't one of the requests of the API, so it is neither in the description nor a tool of the MCP server. The
  /// returned inbox takes the correlation id from the same header as this one.
  ///
  /// `OpenApiRequest` has no authorizer, so anyone who can reach the inbox can read the description, even if every
  /// request of the API is authorized. Besides how to send the requests, it tells the names of the entity types, the
  /// `when(..)` descriptions of the processes and the rollback endpoints.
  ///
  /// The description is made of the schemas of the content types when it is first requested, so that the inbox may be
  /// a constant: a content type Jackson can't describe fails the requests of the description only.
  ///
  /// The version of the description, its `info.version`, is made of its paths: the first 8 hexadecimal digits of the
  /// SHA-256 digest of their JSON, with the properties of the objects and the names of the required properties of the
  /// schemas sorted, as Jackson may find the properties of a content type in another order in another run. It changes
  /// when the requests the description shows change, and stays the same across builds and deployments which don't
  /// change them.
  ///
  /// @param title the title of the API in the description
  /// @throws IllegalArgumentException if the path is not a valid path template (see
  ///                                  [HttpInboxRequest#matching(com.github.thxmasj.backend.http.HttpRequest.Method, String)]),
  ///                                  the path takes all the requests of an inbox request or rollback matched by a
  ///                                  path template, which would then never be routed to, two operations of the
  ///                                  description would have the same id, or this inbox already serves an OpenAPI
  ///                                  description
  HttpInbox openApi(String path, String title);

  /// Returns the inbox with one more inbox request, `HealthCheckRequest`, answering `GET` requests of the path, e.g.
  /// `/health`, with `200 OK`, as long as the process serves HTTP. Whether the database answers isn't checked.
  ///
  /// `HealthCheckRequest` is matched before the requests of this inbox, so it takes the requests of the path, and it is
  /// not stored: it triggers `Health checked` on an entity of the session only, which responds with `Health reported`,
  /// so the health check needs no database and stores nothing. It has no description, so it is neither in the OpenAPI
  /// description nor a tool of the MCP server. The returned inbox takes the correlation id from the same header as this
  /// one.
  ///
  /// @throws IllegalArgumentException if the path is not a valid path template (see
  ///                                  [HttpInboxRequest#matching(com.github.thxmasj.backend.http.HttpRequest.Method, String)]),
  ///                                  the path takes the `GET` requests of an inbox request or rollback matched by a
  ///                                  path template, which would then never be routed to, or this inbox already
  ///                                  answers health checks
  HttpInbox healthCheck(String path);

  /// Returns the inbox with one more inbox request, `WakeupPageRequest`, answering a browser with a page of the
  /// application while the database wakes up (see [DatabaseWakeup]), instead of leaving it to wait for the database.
  /// It takes a `GET` request accepting `text/html`, as a navigation of a browser does, while the database hasn't
  /// answered, and answers it with `503 Service Unavailable`, `Retry-After`, `Cache-Control: no-store` and the page.
  /// Other requests, e.g. of an API client or a health check, and every request once the database has answered, are
  /// routed to the requests of this inbox as before.
  ///
  /// The page and its wording belong to the application, which renders it from how much longer the database is
  /// expected to take, [DatabaseWakeup#remaining()], e.g. to say that the system is starting up again, with the
  /// seconds left, and to reload itself after `retryAfter` with `<meta http-equiv="refresh">`:
  ///
  /// ```java
  /// HttpInbox inbox = HttpInbox.of(requests).wakeupPage(wakeup, Duration.ofSeconds(5), remaining -> Pages.startingUp(remaining));
  /// ```
  ///
  /// `WakeupPageRequest` is matched before the requests of this inbox, and it is not stored: it triggers
  /// `Wake-up page requested` on an entity of the session only, which responds with `Wake-up page served`, so serving
  /// the page needs no database. It has no description, so it is neither in the OpenAPI description nor a tool of the
  /// MCP server. The returned inbox takes the correlation id from the same header as this one.
  ///
  /// @param retryAfter how long a browser should wait before it asks again, in whole seconds, for `Retry-After`
  /// @param page       the page, as HTML, of how much longer the database is expected to take
  /// @throws IllegalArgumentException if `retryAfter` is less than a second, or this inbox already serves a wake-up
  ///                                  page
  HttpInbox wakeupPage(DatabaseWakeup wakeup, Duration retryAfter, Function<Duration, String> page);

  /// Parses JSON content of the type, without checking its Bean Validation constraints, see
  /// [#jsonParser(Class, boolean)].
  static <T> JsonParser<T> jsonParser(Class<T> contentType) {
    return new JsonParser<>(contentType, false);
  }

  /// Parses JSON content of the type, and, if `validate` is true, checks it against its Bean Validation constraints,
  /// such as those of classes generated from an OpenAPI description. The checks take Hibernate Validator, which the
  /// HTTP modules don't depend on: the application adds it, and `requires org.hibernate.validator` if it is modular.
  ///
  /// @throws IllegalStateException if `validate` is true, but Hibernate Validator is missing
  static <T> JsonParser<T> jsonParser(Class<T> contentType, boolean validate) {
    return new JsonParser<>(contentType, validate);
  }

  /// An authorizer for requests requiring a bearer token, RFC 6750, verified by the verifier and with the given scopes.
  /// The authorized subject is the `sub` of the token. A request is refused as section 3 of RFC 6750 says: with 401
  /// and the challenge `Bearer` if it has no bearer token, with 401 and the error `invalid_token` if the token is
  /// invalid or expired, or bound to a key by DPoP, which is only accepted with a proof (see
  /// [#dpopToken(AccessTokenVerifier, DPoPProofs, String...)]), and with 403 and the error `insufficient_scope` if the
  /// token lacks one of the scopes.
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
      Function<String, java.util.Optional<AccessToken>> verify,
      String realm,
      BiFunction<String, AccessToken, java.util.Optional<String>> subject,
      String... requiredScopes
  ) {
    return new AccessTokenAuthorizer<>(Set.of(Scheme.Bearer), null, verify, realm, subject, List.of(requiredScopes));
  }

  /// An authorizer for requests requiring an access token bound to a key of the client by DPoP, RFC 9449: sent as
  /// `Authorization: DPoP <token>`, with a proof made with the key in the `DPoP` header. The token is verified by the
  /// verifier and must have the given scopes and a `cnf.jkt`, and the proof is verified by the proofs (see
  /// [DPoPProofs]): for the method and URL of the request, with the hash of the token, and signed with the key the token
  /// is bound to. The `jti` of the proof is claimed before the request is dispatched, so a proof used again, on any
  /// instance, is refused (see [com.github.thxmasj.backend.transport.inbox.Authorization#authorizedOnce]). The
  /// authorized subject is the `sub` of the token.
  ///
  /// A request is refused as section 7.1 of RFC 9449 says, with the challenge `DPoP` and the algorithms of the proofs:
  /// with 401 if it has no DPoP token, e.g. a bearer token, with 401 and the error `invalid_token` if the token is
  /// invalid, expired or not bound to a key, with 401 and the error `invalid_dpop_proof` if the proof is missing,
  /// invalid or used before, and with 403 and the error `insufficient_scope` if the token lacks one of the scopes.
  static <T> Authorizer<HttpRequest<byte[]>, T, Refused> dpopToken(AccessTokenVerifier verifier, DPoPProofs proofs, String... requiredScopes) {
    return dpopToken(verifier::verify, proofs, null, (_, token) -> java.util.Optional.of(token.subject()), requiredScopes);
  }

  /// An authorizer for requests requiring an access token bound by DPoP, as
  /// [#dpopToken(AccessTokenVerifier, DPoPProofs, String...)], with the token verified by the function, the subject
  /// chosen by the function, and the realm, if not null, in the challenge
  static <T> Authorizer<HttpRequest<byte[]>, T, Refused> dpopToken(
      Function<String, java.util.Optional<AccessToken>> verify,
      DPoPProofs proofs,
      String realm,
      BiFunction<String, AccessToken, java.util.Optional<String>> subject,
      String... requiredScopes
  ) {
    return new AccessTokenAuthorizer<>(Set.of(Scheme.DPoP), java.util.Objects.requireNonNull(proofs, "proofs"), verify, realm, subject, List.of(requiredScopes));
  }

  /// An authorizer for requests with an access token of either kind: a bearer token, as
  /// [#bearerToken(AccessTokenVerifier, String...)], or a token bound by DPoP with its proof, as
  /// [#dpopToken(AccessTokenVerifier, DPoPProofs, String...)]. A token bound to a key must be sent with DPoP, and one
  /// which isn't as a bearer token. A request without a token is refused with the challenges of both schemes.
  static <T> Authorizer<HttpRequest<byte[]>, T, Refused> accessToken(AccessTokenVerifier verifier, DPoPProofs proofs, String... requiredScopes) {
    return accessToken(verifier::verify, proofs, null, (_, token) -> java.util.Optional.of(token.subject()), requiredScopes);
  }

  /// An authorizer for requests with an access token of either kind, as
  /// [#accessToken(AccessTokenVerifier, DPoPProofs, String...)], with the token verified by the function, the subject
  /// chosen by the function, and the realm, if not null, in the challenges
  static <T> Authorizer<HttpRequest<byte[]>, T, Refused> accessToken(
      Function<String, java.util.Optional<AccessToken>> verify,
      DPoPProofs proofs,
      String realm,
      BiFunction<String, AccessToken, java.util.Optional<String>> subject,
      String... requiredScopes
  ) {
    return new AccessTokenAuthorizer<>(Set.of(Scheme.Bearer, Scheme.DPoP), java.util.Objects.requireNonNull(proofs, "proofs"), verify, realm, subject, List.of(requiredScopes));
  }

  /// The challenge of RFC 6750 section 3, of a `WWW-Authenticate` header
  ///
  /// @param realm       the realm, or null for none
  /// @param error       the error, e.g. `invalid_token`, or null for a request without a token
  /// @param description the description of the error
  /// @param scope       the scope required, for `insufficient_scope`, or null
  static String bearerChallenge(String realm, String error, String description, String scope) {
    return AccessTokenAuthorizer.challenge(Scheme.Bearer, realm, error, description, scope);
  }

  /// The challenge of RFC 9449 section 7.1, of a `WWW-Authenticate` header, with the algorithms of [DPoPProofs]
  ///
  /// @param realm       the realm, or null for none
  /// @param error       the error, e.g. `invalid_dpop_proof`, or null for a request without a token
  /// @param description the description of the error
  static String dpopChallenge(String realm, String error, String description) {
    return AccessTokenAuthorizer.challenge(Scheme.DPoP, realm, error, description, null);
  }

}
