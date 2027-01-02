# HTTP

HTTP is a transport of the [inbox](inbox.md) and the [outbox](outbox.md). Its inbox requests are HTTP requests an
`HttpServer` receives, and its outbox requests HTTP requests an `HttpClient` sends, whose replies are HTTP responses.
This page describes what is particular to HTTP; the inbox and outbox pages describe the rest.

| Module      | What it has                                                                                             |
|-------------|---------------------------------------------------------------------------------------------------------|
| http-inbox  | `HttpInbox`, `HttpInboxRequest`, `HttpServer`, `NettyHttpServer`, access tokens, OpenID Connect, OpenAPI |
| http-outbox | `HttpOutbox`, `HttpClient`, `NettyHttpClient`, `JdkHttpClient`, `HttpEventTypes`                         |

## Messages

The messages of HTTP are `HttpRequest<RQ>` and `HttpResponse<RS>`, whose body is the payload, e.g.
`HttpRequest.create(POST, uri, payload)`. A message as sent or received is an `HttpRequest<byte[]>` or
`HttpResponse<byte[]>`, which `HttpRequest.raw(..)` and `HttpResponse.raw(..)` read from the data of an event, as that
is typed as `Object`.

### Headers

The headers of a message are `Headers`: fields of a name and a value, in the order they were sent or received, where a
name may have several values, e.g. a `Set-Cookie` for each cookie, which can't be joined in one header. Names are looked
up without case. `headerValue(name)` of a message is the first value of a header, or null, and `headerValues(name)` all
of them. `Headers.of(name, value, ...)` makes headers of names and values, where a name may repeat, e.g.
`Headers.of("Content-Type", "text/plain")`, and `Headers.builder()` makes them a field at a time. Headers are
immutable, so a header is added to or replaced in a copy, e.g. by a forwarder:

```java
request.headers().with("Authorization", "Bearer " + token)  // replaces any value of the header
response.headers().plus("Set-Cookie", "b=2")                // adds a value after any the header has
request.headers().without("Cookie")                         // removes every value of the header
```

A message is stored in the event log as its start line, a line per value of a header, and its body. Messages are equal
if their headers have the same values for each name, compared without case, with the values of a name joined in order
with `, `, as a recipient may join them (RFC 9110 section 5.3). A header sent once as `a, b` thereby equals one sent
twice, as `a` and `b`, e.g. a request retried through a proxy which joins them. The values of `Set-Cookie`, which can't
be joined, are compared apart.

Each header is stored as a line `name:value`, so a name may not be empty, have a colon or a line break, or start or end
with whitespace, and a value may not have a line break. The pseudo-headers of HTTP/2, such as `:status`, are thereby
not headers. The server answers a request with a header that is invalid, e.g. whose name isn't a token or whose value
has a CR, LF or NUL, with 400 Bad Request, as RFC 9110 section 5.5 and RFC 9113 section 8.2.1 allow, rather than
repairing it. In a response, which the request may already have taken effect by, a CR, LF or NUL in a value is replaced
by a space, as RFC 9110 section 5.5 allows. `JdkHttpClient` gets the headers of a response sorted by name from the HTTP
client of the JDK, so it keeps the order of the values of a name, but not the order of the names.

`singleHeaderValue(name)` is the value of a header a message may have only once, such as `Authorization`, or null if it
has several, which the bearer token authorizer of an inbox refuses with 400 Bad Request and `invalid_request` (RFC 6750
section 3.1), as a proxy in front may have checked another one than the first. A request message must therefore not
have a header the HTTP client of its outbox adds itself, its `fixedHeaders()`, e.g. `Authorization` of a
`NettyHttpClient` with an access token or HTTP Basic credentials, and `DPoP` of one whose access tokens are
[bound by DPoP](#access-tokens-of-a-client): the transition dispatching such a message fails, like
one whose functions throw, so it is neither stored nor sent. `JdkHttpClient` has no fixed headers, and leaves out of a
message the headers the JDK sets itself from the URI and the body, such as `Host` and `Content-Length`.

A header masked in the event log, e.g. `Cookie`, is stored with one `***` for all its values, so a retry with the same
cookies in another number of headers compares equal.

## Inboxes

### Inbox requests

`HttpInboxRequest.matching(..)` builds the [inbox](inbox.md) requests of HTTP, which receive `HttpRequest<byte[]>`s and
reply with `HttpResponse<byte[]>`s, and calls the replies responses. Its builder is the inbox's
`RequestDefinition`, in HTTP's concepts:

| HTTP builder                         | Inbox                                                        |
|--------------------------------------|--------------------------------------------------------------|
| `matching`                           | The matcher of the messages                                  |
| `contentParser`, `deduplicateOn`, `authorizer` | The checks, with a `Refused` of a status code and a challenge as the refusal |
| `process`, `when`                    | The processes, and the routes of the checks                  |
| `normalizer`                         | The normalizer                                               |
| `response`                           | The replies of its own, of a `ResponseEventType`             |
| `rollback`                           | The rollback, with a matcher and checks of its own           |
| `masking`                            | The masking of the messages and replies                      |
| `notStored`                          | An entity type which is not stored                           |

The responses of each kind of reply are in [responses](#responses).

### Describing inbox requests

`matching(method, pathTemplate)` takes the requests with the method and a path matching the template, e.g.
`/orders/{orderId}`. Each segment of the template is either literal or a parameter, `{name}`, which matches any
non-empty segment. The query string is ignored. `pathEntityId(name)` selects the existing entity with the id in a
parameter, and `pathMessageId(name)` takes the message id from one, for the request and for its rollback. Building
an inbox request whose selector names a parameter its template doesn't have, or that is matched by a predicate,
fails.

```java
HttpInboxRequest<Change> ChangeOrder = HttpInboxRequest
    .matching(Method.PUT, "/orders/{orderId}/changes/{changeId}")
    .contentParser(HttpInbox.jsonParser(Change.class, true))
    .deduplicateOn(pathMessageId("changeId"))
    .process(OrderChanged, Orders, RoutedRequest::body, pathEntityId("orderId"))
    .rollback(Rollback
        .matching(Method.DELETE, "/orders/{orderId}/changes/{changeId}")
        .noContent()
        .deduplicateOn(pathMessageId("changeId")))
    .build("ChangeOrder", UUID.fromString("..."));
```

An inbox request matched so can tell a client how to send its requests. Its `description()` is a `RequestDescription`
of:

- its name, method, path template and the parameters of the path,
- its content: none, JSON of the content type of `HttpInbox.jsonParser(..)` and whether it is validated, or
  undescribed for another parser,
- where its message id is, if it is deduplicated,
- how it is authorized: not at all, by an access token, with the scopes it must have and the schemes it may be sent
  with, `Bearer`, `DPoP` or both, if one of the [authorizers of access tokens](#access-tokens) authorizes it, or by
  another authorizer, which doesn't say how,
- its processes: the `when(..)` description, the event type, the entity type, and whether the entity is new, has the
  id in a parameter of the path, or is selected by a function, which doesn't say how,
- its rollback, if it has one, described alike.

The inbox serves an [OpenAPI description](#serving-an-openapi-description) made of it, and the [MCP server](mcp.md)
makes a tool for agents of it. `matching(predicate)` still takes requests
a template can't express, such as the paths with a prefix, but an inbox request matched so, or with a rollback matched
so, has no description.

### Serving an OpenAPI description

`inbox.openApi(path, title)` returns the inbox with one more inbox request, `OpenApiRequest`, which answers
`GET` requests of the path with an OpenAPI 3.1 description of the inbox requests, as JSON:

```java
HttpInbox inbox = HttpInbox.of(List.of(PlaceOrder, ChangeOrder)).openApi("/openapi.json", "Orders");
StateMachine stateMachine = new StateMachine(inbox.entityTypes(), dataSource, schemaName);
```

The description has an operation for every inbox request with a description, and one for its rollback:

| OpenAPI         | From the description                                                                              |
|-----------------|---------------------------------------------------------------------------------------------------|
| `info.version`  | The first 8 hexadecimal digits of the SHA-256 digest of the paths, with the properties and the required properties of the schemas sorted, so it changes when they change and not with the order Jackson finds the properties in |
| Path and method | The path template and method of `matching(method, pathTemplate)`                                  |
| `operationId`   | The name of the inbox request, or `Rollback` and the name for its rollback                        |
| `description`   | The processes, with their `when(..)` descriptions, and the message id a retry gives again          |
| `parameters`    | A string for each parameter of the path, described as the id of an entity or the message id       |
| `requestBody`   | The JSON Schema of the content type, as the [MCP server](mcp.md#tools) makes it; any content for an undescribed parser |
| `responses`     | Only `default`, as a `response(..)` creates its response with a function, which doesn't say what it gives |

An inbox request without a description, e.g. one matched by a predicate, isn't in it, and neither is one all of whose
requests the path template of a request before it with the same method matches, e.g. `GET /orders/{orderId}` or
`GET /orders/new` after `GET /orders/{id}`, as the inbox routes a request to the first one matching it. A path of the
same literal segments and parameters as one before it, e.g. `DELETE /orders/{orderId}` after `GET /orders/{id}`, is
spelled as that one, with its parameters renamed, as OpenAPI doesn't allow both spellings. A request left out has its
rollback left out too, and a request whose rollback is left out doesn't refer to it. The paths of the requests and
rollbacks without a description which are matched by a path template are taken into account too, but not those
matched by a predicate, as what a predicate matches can't be told: a request after one which takes its requests, e.g.
after a request matching every request, is in the description.

The ids of the operations must differ, as OpenAPI requires, so `openApi` fails if a request is named as another, or as
`Rollback` and the name of one with a rollback. The description is made of the schemas of the content types when it
is first requested, rather than when `openApi` is called, so that an inbox serving it may be a constant: a content
type Jackson can't describe fails the requests of the description only, with 500 Internal Server Error, rather than
the initialization of the constant. Once made, it doesn't change while the application runs.

`OpenApiRequest` is matched before the requests of the inbox, so it takes the requests of the path even from a request
matched by a predicate that would match them too. `openApi` fails if it would take all the requests of an inbox
request or rollback matched by a path template, i.e. a `GET` whose path template the path matches, e.g. `GET
/openapi.json` or `GET /{name}` with the path `/{name}`, as that request would never be routed to, while the
[MCP server](mcp.md) would still make a tool of it. A request matched by a predicate isn't checked. It is a request
like any other, routed by `RequestRouting`, but not stored: it triggers `OpenAPI description requested` on an `OpenApi`
entity, also not stored, which responds with `OpenAPI description served`, 200 OK. Serving the description thereby
needs no database. It is matched by a predicate, so it has no description of its own: it isn't one of the requests of
the API, so it is neither in the description nor a tool of the MCP server. An inbox serves one description, so calling
`openApi` on an inbox that already serves one fails.

!!! warning "The description is public"

    `OpenApiRequest` has no authorizer, and `openApi` takes none, so anyone who can reach the inbox can read the
    description, even if every request of the API requires a bearer token. Besides how to send the requests, the
    description tells the names of the entity types, the `when(..)` descriptions of the processes and the rollback
    endpoints. Serve it only from an inbox whose requests may be told so, e.g. one behind a gateway which authorizes
    the requests of the path, or leave `openApi` out.

### Answering health checks

`healthCheck` adds an inbox request, `HealthCheckRequest`, which answers `GET` requests of a path with `200 OK` and
`OK` as `text/plain`, as long as the process serves HTTP, e.g. for the liveness probe of a container platform:

```java
HttpInbox inbox = HttpInbox.of(List.of(PlaceOrder)).healthCheck("/health");
```

Like `OpenApiRequest`, it is matched before the requests of the inbox, and isn't stored: it triggers `Health checked`
on a `HealthCheck` entity, also not stored, which responds with `Health reported`, so a health check needs no database
and stores nothing, also while the database [wakes up](#answering-while-the-database-wakes-up). It has no
description, so it is neither in the OpenAPI description nor a tool of the MCP server. Whether the database answers
isn't checked. `healthCheck` fails if the path takes the `GET` requests of an inbox request, or the inbox already
answers health checks.

### Answering while the database wakes up

A database which pauses after a period without connections, such as a serverless Azure SQL database, takes about a
minute to resume. An application built on [a pool which doesn't wait for it](databases.md#starting-without-waiting-for-the-database)
listens while it does, and the requests that need the database wait for it, or fail, meanwhile. `inbox.wakeupPage(wakeup,
retryAfter, page)` returns the inbox with one more inbox request, `WakeupPageRequest`, which answers a browser with a
page of the application instead, so that the user sees that the system is starting up rather than nothing:

```java
DatabaseWakeup wakeup = new DataSourceBuilder(database, config).buildWaking(Duration.ofSeconds(60), Clock.systemUTC());
HttpInbox inbox = HttpInbox.of(requests)
    .wakeupPage(wakeup, Duration.ofSeconds(5), remaining -> Pages.startingUp(remaining.toSeconds()));
StateMachine stateMachine = StateMachine.builder(inbox.entityTypes(), database, database.client(wakeup.dataSource()), schemaName).build();
HttpServer server = new NettyHttpServer(stateMachine, inbox);
// An ordinary cold start, where the database is up, shows no page, as the host holds the requests until the
// application listens
wakeup.await(Duration.ofSeconds(3));
HttpServer.Listening listening = server.listen(port);
```

`WakeupPageRequest` takes a `GET` request which accepts `text/html`, as the navigation of a browser does, while the
database hasn't answered, and answers it with 503 Service Unavailable, `Retry-After` of `retryAfter` in whole seconds,
`Cache-Control: no-store` and the page as `text/html`. The page and its wording belong to the application, which
renders it from how much longer the database is expected to take: e.g. that the system is starting up again, with the
seconds left, and a `<meta http-equiv="refresh">` that reloads it after `retryAfter`. Other requests, e.g. those of an
API client or a health check, and every request once the database has answered, are routed to the other inbox requests
as before.

Like `OpenApiRequest`, it is matched before the requests of the inbox, and isn't stored: it triggers `Wake-up page
requested` on a `WakeupPage` entity, also not stored, which responds with `Wake-up page served`, so the page needs no
database. It has no description, so it is neither in the OpenAPI description nor a tool of the MCP server. Calling
`wakeupPage` on an inbox that already serves a wake-up page fails.

### The HTTP server

The `HttpServer` receives HTTP requests and passes them to the [inbox](inbox.md), which is created of the inbox
requests and given to the state machine and the server:

```java
HttpInbox inbox = HttpInbox.of(List.of(PlaceOrder));
StateMachine stateMachine = new StateMachine(inbox.entityTypes(), dataSource, schemaName);
HttpServer.Listening server = new NettyHttpServer(stateMachine, inbox).listen(port);
```

`HttpServer` is the interface of the server, and `NettyHttpServer` its implementation with reactor-netty, whose
`options(...)` configure the reactor-netty server, e.g. with a host, TLS or protocols. `listen` returns an
`HttpServer.Listening`, which gives the port, e.g. the ephemeral one of port 0, and is closed to stop the server.
`NettyHttpServer` shuts down gracefully: `close` stops accepting connections, closes the idle ones, and lets the
requests being answered finish within a time, 10 seconds unless another is given. It then closes the connections left
and returns, so that e.g. a shutdown hook goes on to close the state machine. `close` can't be called on a thread
which mustn't block, such as one answering requests. `awaitClosed()` waits until `close` has returned, so the requests
being answered have finished or been cut off, e.g. in the main thread of an application whose shutdown hook closes the
server.

The server answers 504 Gateway Timeout if the response isn't given within its response timeout, counted from when the
request is received, the reading of its body included, 30 seconds unless another is given to the
constructor, as in `new NettyHttpServer(stateMachine, inbox, Duration.ofSeconds(5))`. An event triggered by the
processing of the request, or of the outcome of an action the request triggers, which is rejected but may be accepted
shortly, is tried again only until a second before the response timeout passes, so that the transition handles the
rejection, and the client gets its response rather than the timeout (see
[processing an event](entities.md#processing-an-event)).

Every request the server receives goes to the inbox: there are no filters in front of it, whose work would be left
out of the event log. What an application answers by itself, e.g. a [health check](#answering-health-checks), a
static file or a page, is an inbox request too, one which is [not stored](inbox.md#requests-not-stored) if it needs no
database, and authenticating a
request is the [authorizer](#access-tokens)'s.

The request is stored as the server received it, a header received several times as several, in the order received,
and the server sends every value of a header of the response, e.g. two `Set-Cookie` headers. A request with an
invalid header or URI is answered with 400 Bad Request at once, and one with a method the server doesn't know, e.g.
`PROPFIND`, with 501 Not Implemented, and neither is stored. See [headers](#headers).

### Correlation ids

The inbox's `trigger()` takes the correlation id of a request from the header `X-Correlation-Id`, or from the header
given with `inbox.correlationIdHeader("CorrelationId")`, and generates one prefixed with `SYS-` for a request without
the header. The inbox `correlationIdHeader` returns has the same entity types, so it can be given to a server of a
state machine created with the entity types of the first.

### Responses

The replies of the inbox are HTTP responses, with the status code of each kind of reply:

| Response                                                         | Status code                      |
|------------------------------------------------------------------|----------------------------------|
| `RequestCompleted`, a rollback which rolled back                 | 201 Created                      |
| `InvalidRequestCompleted`, invalid content, message id or header, no inbox request matching, no process for the content | 400 Bad Request |
| A message id used by a different request, or a second rollback   | 400 Bad Request, `Conflict`      |
| A request whose message id a rollback has taken                  | 422 Unprocessable Entity         |
| A retry whose first response has a masked header                 | 409 Conflict                     |
| A refused `Authorization`                                        | Its status code, e.g. 401 or 403 |
| `FailedRequestCompleted`, or a transition which throws           | 500 Internal Server Error        |
| A method the server doesn't know                                 | 501 Not Implemented              |
| No response within the response timeout                          | 504 Gateway Timeout              |
| A `response` of the inbox request                                | The one it makes                 |

### Masking in an inbox

Every inbox request masks the values of the headers which carry credentials (`Masking.CREDENTIALS`): `Authorization`,
`Proxy-Authorization`, `DPoP` and `Cookie` of the requests it stores, and `Set-Cookie` of the responses. `masking` adds what
else is [masked](inbox.md#masking), of requests and of responses apart: of a request, other headers
(`requestHeaders`), query parameters, and the fields of an `application/x-www-form-urlencoded` body, and of a
response, other headers (`responseHeaders`) or the whole body:

```java
HttpInboxRequest<Callback> SignInCallback = HttpInboxRequest
    .matching(Method.GET, "/callback")
    .contentParser(Callback::parse)
    .masking(Masking.queryParameters("code").andResponseBody())
    .process(CallbackReceived, Sessions, RoutedRequest::body, (_, callback) -> entityId(callback.state()))
    .build("SignInCallback", UUID.fromString("..."));
```

What is masked is replaced by `***` in the event log, e.g. `GET /callback?state=…&code=***` with `Cookie: ***`, while
the transitions read the code and the cookie, and the client gets the response's `Set-Cookie`.

Form fields are masked in the body of a request declared `application/x-www-form-urlencoded`. The body of a request
which isn't declared a form is masked as a whole, as the client may have sent the fields with another content type by
mistake.

### Access tokens

Inbox requests requiring an access token, e.g. one issued by the
[identity provider](https://github.com/the-backend-project/identity-provider/blob/main/docs/identity-provider.md#signing-users-in), take
`HttpInbox.bearerToken(verifier, scopes...)` as their authorizer, which authorizes the `sub` of the bearer token if the
verifier finds it valid and it has the scopes. The `AccessTokenVerifier` is given the keys of the issuer, its issuer
URI and optionally the audience the tokens must have:

```java
var verifier = AccessTokenVerifier.fetchingKeys(
    URI.create("https://idp.example.com/.well-known/jwks.json"),
    URI.create("https://idp.example.com"),
    "payments-api",
    Clock.systemUTC()
);
var authorizer = HttpInbox.bearerToken(verifier, "payments");
```

The verifier accepts JWT access tokens as profiled by [RFC 9068](https://www.rfc-editor.org/rfc/rfc9068): of type
`at+jwt`, signed with RS256 by a key of the issuer, of the issuer, not expired, for the audience if one is given, and
with the claims `sub` and `client_id`. A refused request is answered as
[RFC 6750](https://www.rfc-editor.org/rfc/rfc6750#section-3) says, with a `WWW-Authenticate` header: 401 and the
challenge `Bearer` without a bearer token, 401 and the error `invalid_token` with a token that is invalid or expired,
403 and the error `insufficient_scope` with a token lacking a scope, and 400 and the error `invalid_request` with
several `Authorization` headers, as a proxy in front may have checked another one than the first. An authorizer
returns an `Authorization<Refused>`, either authorized with the subject, as `Authorizations.authorized(subject)`, or refused
with a `Refused` giving the status code, challenge and reason of the response; `Authorizations.refused(reason)` refuses with 400.
A token bound to a key by [DPoP](#dpop-bound-access-tokens) is refused as invalid, as it is only accepted with a proof.

The audience is compared with each value of `aud` with both normalized as resources of
[RFC 8707](https://www.rfc-editor.org/rfc/rfc8707), by `Resources.normalized(value)`: the scheme and host in lower
case, without a default port, which is read as a number, so `:0443` is one too, and without trailing slashes or an
empty query. An API configured with `https://orders.example.com/` thus accepts a token for `https://orders.example.com`,
the form the identity provider puts in `aud`, and one configured with `https://orders.example.com` accepts a token of
a provider which puts the resource in `aud` as it was registered, with a trailing slash. A value which is not an
absolute URI, such as `payments-api`, is compared as it is.

`HttpInbox.bearerToken(verify, realm, subject, scopes...)` does the same with a function verifying the token, e.g. with
the keys of an issuer the application is itself, a realm for the challenge, and the subject the request is authorized
for, of the token and its claims, which refuses the token as invalid if it is empty. The
[identity provider](https://github.com/the-backend-project/identity-provider) authorizes its registrations and UserInfo requests so, for the client id and
for the `jti` of the token. `HttpInbox.bearerChallenge(realm, error, description, scope)` gives the challenge of a
refusal made otherwise.

`AccessTokenVerifier.fetchingKeys` fetches the keys from the `jwks_uri` with the HTTP client of the JDK when it is
created, and fails if it can't. It follows the key rotation of the issuer: a token signed with a key it doesn't know is
refused, and makes it fetch the keys again in the background, but at most every 30 seconds after the last attempt, so
tokens of random key ids can't make it fetch more often. Verifying a token never waits for the issuer. Keys fetched
again which are not valid, e.g. none, are not used, and the keys fetched before are kept. As the first token signed
with a new key may be refused, an issuer should publish a new key before signing with it, as the
[identity provider](https://github.com/the-backend-project/identity-provider/blob/main/docs/identity-provider.md#running) is rotated. A verifier created with a JWK set,
`new AccessTokenVerifier(jwkSet, issuer, audience, clock)`, only knows those keys.

### DPoP-bound access tokens

An access token bound to a key of the client by [DPoP](https://www.rfc-editor.org/rfc/rfc9449) is of no use to
whoever steals it without the key: the client sends it as `Authorization: DPoP <token>`, with a proof in the `DPoP`
header, a JWT signed with the key for that request alone. The token has the thumbprint of the key as its `cnf.jkt`.
`HttpInbox.dpopToken(verifier, proofs, scopes...)` takes only such tokens, and `HttpInbox.accessToken(verifier,
proofs, scopes...)` takes either kind, for an API whose clients don't all use DPoP. `DPoPProofs` verifies the proofs,
given the URL the clients call the server at:

```java
var proofs = new DPoPProofs(URI.create("https://payments.example.com"), Clock.systemUTC());

HttpInboxRequest<Payment> PayInvoice = HttpInboxRequest
    .matching(Method.PUT, "/payments/{paymentId}")
    .contentParser(HttpInbox.jsonParser(Payment.class))
    .deduplicateOn(pathMessageId("paymentId"))
    .authorizer(HttpInbox.dpopToken(verifier, proofs, "payments"))
    .process(PaymentRequested, Payments, RoutedRequest::body, newEntity())
    .build("PayInvoice", UUID.fromString("..."));
```

A valid request authorized so is `Request authorized once`, which claims its proof before its message id is claimed,
and is `Request rejected as replayed` if the proof was used before. A request authorized by a bearer token has neither,
as the diagram of [PlaceOrder](inbox.md) shows:

<object data="../images/com.github.thxmasj.backend.http.inbox.PayInvoice.svg" type="image/svg+xml"></object>

[Open the PayInvoice diagram in full size](images/com.github.thxmasj.backend.http.inbox.PayInvoice.svg)

A proof is valid if it has the type `dpop+jwt`, is signed with RS256, PS256 or ES256 by the public key in its header,
an RSA key of 2048 to 4096 bits or an EC key of P-256, is issued within the last 60 seconds, give or take 10, and is
for the request: its `htm` is the method, its `htu` the base URL with the path of the request, without query and
fragment and compared after the normalization of [RFC 3986](https://www.rfc-editor.org/rfc/rfc3986#section-6.2.2),
e.g. `%7e` is `~` and `/a/./b` is `/a/b`, and its `ath` the hash of the access token. The `htu` is compared with the configured base URL rather than
the URL the server sees, which a proxy in front may have changed. The key must be the one the token is bound to. A
proof is used once: its `jti` is claimed, as [a credential used once](inbox.md#credentials-used-once), before the
request is dispatched, or a rollback handled, so that a request replayed with it, on any instance, is refused.
Server-provided nonces are not supported.

A refused request is answered as [RFC 9449](https://www.rfc-editor.org/rfc/rfc9449#section-7.1) says, with the
challenge `DPoP` and the algorithms the proofs may have, as in `DPoP algs="RS256 PS256 ES256"`: 401 without a DPoP
token, 401 and the error `invalid_token` with a token which is invalid, expired or not bound to a key, 401 and the error
`invalid_dpop_proof` with a proof which is missing, invalid, of another key or used before, 403 and the error
`insufficient_scope` with a token lacking a scope, and 400 and the error `invalid_request` with several `Authorization`
headers. Several `DPoP` headers make the proof invalid. The request reusing a proof is
rejected as `Request rejected as replayed`, of severity `Warning`. `accessToken` refuses a request without a token with
the challenges of both schemes, and a bound token sent as a bearer token, or a token which isn't bound sent with
DPoP, with the challenge of the scheme it was sent with and that of the scheme to send it with.

`dpopToken(verify, proofs, realm, subject, scopes...)` and `accessToken(verify, proofs, realm, subject, scopes...)`
verify the token by a function, as `bearerToken(verify, realm, subject, scopes...)` does. An authorizer of an inbox
request which calls one of them, rather than being one, e.g. to authorize for the content too, is made an authorizer
which may authorize once with `Authorizer.once(authorizer)`, as the inbox only claims the proofs of such authorizers.
`HttpInbox.dpopChallenge(realm, error, description)` gives the challenge of a refusal made otherwise. `PresentedToken.of(request)`
gives the scheme and the token of the `Authorization` header of a request, if it has one with a token, for a transition
reading the token itself. `DPoPProofs.verify(proof, request, accessToken)` verifies a proof without claiming it, e.g.
at a token endpoint, which binds the tokens it issues to the key of the proof and claims the `jti` itself.

### Signing users in with OpenID Connect

`OpenIdConnectClient` signs users of a web app in with an OpenID Connect provider, e.g. Microsoft Entra ID or the
[identity provider](https://github.com/the-backend-project/identity-provider/blob/main/docs/identity-provider.md#signing-users-in), with the
[authorization code flow](https://openid.net/specs/openid-connect-core-1_0.html#CodeFlowAuth). The identity provider
signs its users in with its upstream provider by it, and the [backoffice](backoffice.md#signing-in) its users. It
builds the requests and verifies the responses, while the app keeps the state of the sign-in, in a cookie or an entity:

```java
var client = new OpenIdConnectClient(new OpenIdConnectClient.Config(
    URI.create("https://login.microsoftonline.com/<tenant>/v2.0"),
    "my-app",
    clientSecret,  // or null for a public client
    "openid email profile",
    URI.create("https://app.example.com/callback")
));
// A sign-in: redirect the user, and keep the secret in a cookie, and its nonce in the entity of the sign-in
Mono<URI> url = client.authorizationUrl(state, secret);
String nonce = OpenIdConnectClient.nonce(secret);
// The callback: the token request redeeming the code, which an at-most-once outbox request sends
Mono<HttpRequest<String>> tokenRequest = client.tokenRequest(code, secret);
// The response the outbox tells: the verified claims of the ID token
Mono<JWTClaimsSet> claims = client.verifyWithNonce(tokenResponse, nonce);
```

- The endpoints are found by [OpenID Connect Discovery](https://openid.net/specs/openid-connect-discovery-1_0.html)
  when first needed, so an app can be a client of itself, and discovery is tried again if it failed. `discover()`
  discovers them at once, e.g. to fail at startup. `discover(timeout)` waits for a provider that is unavailable, such
  as one starting from zero instances: it tries again, at growing intervals of up to 10 seconds, while the provider
  can't be reached, doesn't answer in time or answers with a server error, 408 or 429, until the timeout. A provider
  that answers otherwise, e.g. without a discovery document or with another issuer, fails at once.
- The secret of a sign-in, e.g. of `Secrets.generate()`, is kept in the browser the sign-in was started in. The PKCE
  verifier (S256) and the nonce are derived from it, which binds the sign-in to that browser. A secret which is not a
  valid PKCE verifier, 43 to 128 characters of letters, digits and `-._~`, fails the sign-in at once.
- A code can be redeemed only once, so send the token request of `tokenRequest(code, secret)` by an at-most-once
  outbox request, [masking](#masking-in-an-outbox) the code and the verifier of its form and the body of its response.
  The outbox sends it once the transition dispatching it is stored, so a transition calculated again, e.g. after a
  concurrent change of its entity, doesn't redeem the code twice. Verify the response with
  `verifyWithNonce(tokenResponse, nonce)` in the transaction the outbox tells it in, where the secret isn't known, as
  the nonce, `OpenIdConnectClient.nonce(secret)`, can be stored, unlike the secret, or with
  `verify(tokenResponse, secret)` where it is. `JdkHttpClient` sends the requests of an outbox with the HTTP client of
  the JDK, e.g. in a native image.
- A confidential client authenticates with its secret by HTTP Basic, a public client without a secret sends its
  `client_id` instead.
- The ID token must be signed with RS256, ES256 or PS256 by a key of the provider, issued by the provider for the client,
  not expired, and have the nonce of the secret. The keys of the provider are fetched again for a key not among them,
  at most every 30 seconds, while the ID token is verified on a worker thread.

`Secrets` generates and hashes secrets of 256 bits, such as the secret of a sign-in, a code or a session token, and
`Form` parses and encodes forms and queries, as the identity provider and the backoffice do.

The sign-in is not an authorizer of inbox requests, like `bearerToken`: an authorizer checks one request, while a
sign-in takes several, redirecting the user, keeping a secret in a cookie, and redeeming the code. It is done in the
transitions of an entity, such as the backoffice's sessions, which keep the secret, the code and the tokens out of the
event log by [masking](#masking-in-an-inbox), and redeem the code by an at-most-once outbox request.

## Outboxes

`HttpOutbox.atLeastOnce()` and `HttpOutbox.atMostOnce()` build the [outbox](outbox.md) requests of HTTP, which send
`HttpRequest<RQ>`s and get `HttpResponse`s. The outbox marshals the payload of a request with its `requestPayloadType`
into the bytes sent, an `HttpRequest<byte[]>`, and the callbacks get the response with the payload parsed by the
`contentParser`, as an `HttpResponse<RS>`. A request without a payload, such as a GET request, is sent without a body,
whatever the `requestPayloadType`. A payload that can't be marshalled would fail the same way at every attempt to send
it, so the transition dispatching the request fails, like one whose functions throw, and the request is neither stored
nor sent. Their builders are the outbox's, in HTTP's concepts:

| HTTP builder                           | Outbox builder                     |
|----------------------------------------|------------------------------------|
| `requestPayloadType`, `responsePayloadType` | The data types of the messages and replies |
| `forwarder(httpClient)`                | The transport                      |
| `contentParser`                        | `replyParser`                      |
| `isRejectedByInvalidResponse`          | `isRejectedByInvalidReply`         |
| `isFailureByInvalidResponseTransient`  | `isFailureByInvalidReplyTransient` |
| `onMissingResponse`                    | `onNoReply`                        |
| `onValidResponseUnknown`               | `onValidReplyUnknown`              |
| `onInvalidResponseRejection`           | `onInvalidReplyRejection`          |
| `onInvalidResponseUnknown`             | `onInvalidReplyUnknown`            |
| `rollbackOnAcceptedOutbox`, `rollbackOnUnknownOutbox` | The rollback outboxes of `build` |
| `notStored()`, after `isRejectedByInvalidResponse` | `notStored()`, for a request [not stored](outbox.md#requests-not-stored) |

The [AtLeastOnce example](outbox.md#example) and the [AtMostOnce example](outbox.md#example_1) of the outbox are HTTP
outboxes.

What a request [sent and received](outbox.md#reading-what-a-request-sent-and-received) is read in HTTP's concepts with
`HttpOutbox.response(request, log)`, the last response stored as an `HttpResponse`, with the payload the content parser
made of it, or with the body as bytes if it wasn't valid, and `HttpOutbox.requestPayloadType(request)`, the
`requestPayloadType` the request was built with, e.g. to tell apart the requests of a process by what they carry.

### Failures

Besides the failures of every outbox, the HTTP transport has its own, in `HttpEventTypes`:

| Event type          | Sent | What happened                                                                                     |
|---------------------|------|---------------------------------------------------------------------------------------------------|
| `ConnectionFailed`  | No   | The connection couldn't be made, as the host is unknown or unreachable, the connection was refused, another I/O failure came before the request was started, e.g. of the TLS handshake (which only the `NettyHttpClient` can tell, so with the `JdkHttpClient` such a failure is taken to have come after it), no connection was free in the pool of the `NettyHttpClient`, or, in HTTP/2, the request's stream was never opened, as the connection was closing or allowed no more streams, or the server refused the stream or went away before it, which tells that it didn't process the request |
| `NoAccessToken`     | No   | The `NettyHttpClient` has no access token for the request which hasn't expired by shortly before the inflight timeout, as its `AccessTokenSupplier` hasn't fetched one yet or the one it fetched last has expired before it fetched the next one |
| `ConnectionDropped` | Maybe | The connection broke after it was made, e.g. as the other system closed it before the whole response came, or, in HTTP/2, reset the request's stream otherwise, e.g. as it requires HTTP/1.1 (see [Clients](#clients)), or went away after it, or the `NettyHttpClient` reset it, as the other system broke the protocol on it |
| `ResponseTooLarge`  | Yes  | The response body was larger than the `NettyHttpClient` takes (`maxResponseBodySize(...)`, see [Clients](#clients)), so the other system handled the request, but the client didn't read the response |

A timeout of the HTTP client is `TimeoutExpired`, and an exception it throws, also rather than giving a `Mono`,
`SendFailed`. In an `AtMostOnce` request, `ConnectionFailed` and `NoAccessToken` have the
[severity](monitoring.md#severity) `Warning`, as every failure before which a request wasn't sent does there.

### Clients

An outbox sends its requests with the `HttpClient` it is given as its `forwarder(...)`. The http-outbox module has two:

- `NettyHttpClient` sends them with reactor-netty, with a client `NettyHttpClientBuilder` builds, e.g. with a response
  timeout, TLS protocols and certificates. Over TLS the client speaks HTTP/2 as well as HTTP/1.1, and offers both by
  ALPN, so it speaks HTTP/2 with a server that does, and HTTP/1.1 with one that doesn't. Over `http://` it speaks
  HTTP/1.1, without upgrading to HTTP/2 (h2c). The clients share a pool of connections, other than reactor-netty's
  default pool, which sends the requests in flight at the same time to a server speaking HTTP/2 on one connection, opens
  another only when the server allows no more streams on those it has, and closes a connection idle for a minute. It
  keeps the connections of each server and client apart, as each client has TLS of its own.
  `http11Only()` makes a client that speaks and offers HTTP/1.1 only, e.g. for a server whose HTTP/2 misbehaves. Those
  clients share another pool, which also closes a connection idle for a minute. Both pools let go of what they keep
  for a server once it has had no connections for five minutes, so a client of hosts anyone can name, e.g. one that
  fetches documents from the URLs it is given, doesn't keep something for every host it has been sent to, as
  reactor-netty's default pool does for as long as the process runs. A client opens at most twice the number of
  processors, and at least 16, connections to a server, and a request waits for a connection, or a stream of HTTP/2,
  for at most 45 seconds, as in reactor-netty's default pool. A client speaking HTTP/1.1 only also has at most twice as many
  requests waiting for a server as it may have connections, and fails a request beyond that at once as
  `ConnectionFailed`. reactor-netty's pool of HTTP/2 doesn't limit the requests waiting, but the requests a client
  speaking HTTP/2 sends in HTTP/1.1 to a server requiring it are limited so too, to twice the connections. `maxConnections(n)` and
  `maxWaitForConnection(duration)` set other limits, e.g. a wait up to the longest deadline of the requests, and
  `maxWaitingRequests(n)` another limit of the requests waiting of a client speaking HTTP/1.1 only, or no wait at all
  with `maxWaitingRequests(0)`, which `build()` refuses for a client speaking HTTP/2. The limits hold for the
  connections of each client built, as reactor-netty keeps those of each client and server apart, so a client that is
  to limit the connections to a server is built once. The clients given the same limits share a pool with those
  limits, which the builder keeps for as long as the process runs, so the limits are fixed, not computed for each
  request, such as the time left to a deadline. A client speaking HTTP/2 offers only the TLS protocols and
  ciphers HTTP/2 allows (RFC 9113 section 9.2): TLS 1.2 and 1.3, and the ciphers that aren't on the list of those RFC 9113
  prohibits (appendix A), those without an ephemeral key exchange or AEAD, by default those Netty offers for HTTP/2, so
  that a server can't choose HTTP/2 with one it would then refuse it with. A server that has only others, such as a
  cipher of CBC, takes a client built with `http11Only()`, which offers them too, and `build()` refuses
  `tlsProtocols(...)` or `tlsCiphers(...)` with others for a client that isn't, as well as ciphers named other than by
  their standard names (or Java's, starting with `SSL_`), e.g. by OpenSSL's, which can't be checked. A server that tells the client it requires HTTP/1.1, by resetting a stream or going away with
  `HTTP_1_1_REQUIRED` or `INADEQUATE_SECURITY`, e.g. to ask for a client certificate once it has the request, is sent
  the next requests in HTTP/1.1, for as long as the client lives, also those an outbox sends again, by the client as it
  was given, e.g. with a proxy added after it was built, but with the TLS of the builder. The request of a stream it
  reset so is `ConnectionDropped`, as it may have been processed. It can add an access token to every request, from an
  `AccessTokenSupplier` (see [Access tokens of a client](#access-tokens-of-a-client)), or HTTP Basic credentials.
  It resolves host names with Netty's asynchronous DNS resolver, reactor-netty's default, with the name servers and
  search domains of `/etc/resolv.conf` and the hosts file, so a slow name server, or one that never answers, holds up
  only the requests to the hosts it is asked for, not the other requests of the client.
  `maxResponseBodySize(bytes)` caps the size of a response body, e.g. for a client that fetches from servers it doesn't
  trust: a response whose `Content-Length` is larger fails at once, and one whose body grows larger fails as soon as
  more bytes than that have come, without reading the rest, with a `ResponseTooLargeException`. Over HTTP/1.1 the
  client closes the connection, and over HTTP/2 it resets the request's stream, so the other requests on the
  connection go on. Without it, a body of any size is read into memory.
- `JdkHttpClient` sends them with the HTTP client of the JDK, e.g. in a native image.

A request is sent with the method, URI, headers and body of its message, and the headers the client adds, its
`fixedHeaders()` (see [headers](#headers)).

### Access tokens of a client

An `AccessTokenSupplier` gets access tokens from a token endpoint by the client credentials grant, e.g. from the
[identity provider](https://github.com/the-backend-project/identity-provider/blob/main/docs/identity-provider.md#endpoints), and gets the next one 10 seconds before the last one expires. The
client authenticates with its secret, by HTTP Basic (`client_secret_basic`), or with a client assertion signed with its
private key (`private_key_jwt`):

```java
var supplier = new AccessTokenSupplier.Builder(httpClient, URI.create("https://idp.example.com/token"))
    .privateKeyJwt("journal", System.getenv("CLIENT_KEY"), URI.create("https://idp.example.com"))
    .scopes(List.of("payments"))
    .dpop()
    .build();
var client = new NettyHttpClient(new NettyHttpClientBuilder().responseTimeout(Duration.ofSeconds(10)).build(), supplier);
```

`clientCredentials(id, secret)` authenticates with a secret. `privateKeyJwt(clientId, jwk, audience)` signs with the
private key of a JWK, an RSA key by its `alg`, RS256 or PS256, or by RS256 if it has none, or an EC key of P-256 by
ES256, with its `kid` if it has one. `privateKeyJwt(clientId, pem, keyId, audience)` signs with a private key in PEM,
PKCS #8 (`-----BEGIN PRIVATE KEY-----`), an RSA key by RS256 or an EC key of P-256 by ES256, with the key id given, or
none if it is null. A key which can't sign is refused with an `IllegalArgumentException` when it is given. Each token
request has a new assertion, as an assertion can be used once: of the explicit type of RFC 10070, `typ`
`client-authentication+jwt`, with the client id as `iss` and `sub`, the audience as `aud`, a new `jti`, the `iat` and an `exp` 60 seconds later. The audience
is the issuer, as [RFC 10070](https://www.rfc-editor.org/rfc/rfc10070) requires and the identity provider accepts, or
the token endpoint for a provider which requires that, e.g. Microsoft Entra ID (see
[Client assertions](https://github.com/the-backend-project/identity-provider/blob/main/docs/identity-provider.md#client-assertions)). `assertionType(type)` gives the assertions another `typ`,
e.g. `JWT`, or none if it is null, for a provider which refuses the explicit type, as one checking the type as Nimbus
does by default may.

`dpop()` binds the tokens by [DPoP](https://www.rfc-editor.org/rfc/rfc9449) to a key pair the supplier generates when it
is built and keeps, an EC key of P-256: each token request has a proof of the key, and a `NettyHttpClient` given the
supplier sends a token of the `token_type` `DPoP` as `Authorization: DPoP <token>`, with a new proof in the `DPoP`
header each time it sends a request, also when an outbox sends it again. A proof has the method of the request as its
`htm`, its URL without user info, query and fragment as its `htu`, with the scheme and host in lower case and
without the default port, and the hash of the token as its `ath`. A token endpoint which
doesn't bind tokens gives a token of the type `Bearer`, which is sent as a bearer token. The assertions and proofs are
signed with the JDK's own cryptography, by Nimbus JOSE + JWT.

A server may require a nonce of its own in the proofs (RFC 9449 section 8 and 9): a token request refused with 400 and
the error `use_dpop_nonce`, or a request refused with 401 and that error in its `DPoP` challenge, is sent once more at
once, with a new proof of the nonce of its `DPoP-Nonce` header, waiting for a token only for what is left of the time
the request may wait, and the response to that is the one given. The error is found in the `DPoP` challenge wherever
it is among the challenges of the header. The supplier
keeps the nonce each server, by its origin, without the default port, gave last, for the next proofs to it, of the
100 servers it sent requests to last. A token endpoint no proof can be made for, as its URL has no host, is refused
with an `IllegalArgumentException` when the supplier is built.

`token(maxWait)`, `get()` and `current()` give the token alone, e.g. for a client of another library. A token bound by
DPoP is of no use without a proof, so only a `NettyHttpClient` given the supplier sends one, also when it is given as a
`Supplier<String>`. `JdkHttpClient` sends no
access tokens.

### Masking in an outbox

Every `AtMostOnce` request of HTTP which is stored masks the headers which carry credentials
(`Masking.CREDENTIALS`), e.g. its `Authorization`, and `masking(...)`, after `isRejectedByInvalidResponse`, adds what
else is [masked](outbox.md#masking), as an [inbox](#masking-in-an-inbox) does, e.g. the form fields of a token request
and the body of its response:

```java
HttpOutbox.atMostOnce()
    // ...
    .isRejectedByInvalidResponse(d -> d.t1().statusCode() >= 400)
    .masking(Masking.formFields("code", "code_verifier").andResponseBody())
    .build("TokenRequest", UUID.fromString("..."));
```

A body which can't be read as the payload once masked, e.g. a masked JSON body, is stored as none.
