# Inboxes

An inbox is the set of requests an application receives. Each type of request is an inbox request: an entity type
whose entities are the requests of that type, with content of one type, which trigger one event type on one entity
type of the application. Like an [outbox](outbox.md) request, every request has a state and an event log of its own,
drawn in the same kind of state diagram as the entities of the application (see the [state diagrams](#state-diagrams)).

What this page describes, the routing, deduplication, rollback and masking of the requests, has nothing to do with how
the requests are received, so the inbox is in a module of its own, transport-inbox, and receives its requests with a
[transport](#transports). A transport has a page of its own, on what is particular to it:

| Transport         | Requests      | Replies        | Module                                             |
|-------------------|---------------|----------------|----------------------------------------------------|
| [HTTP](http.md)   | `HttpRequest` | `HttpResponse` | http-inbox                                         |
| [Kafka](kafka.md) | `KafkaRecord` | `Outcome`      | kafka-inbox, in [transport-kafka][transport-kafka] |

[transport-kafka]: https://github.com/the-backend-project/transport-kafka

The examples on this page use the HTTP transport, whose inbox requests are `HttpInboxRequest`s, and whose builder calls
the replies responses (see [HTTP inboxes](http.md#inbox-requests)).

```java
HttpInboxRequest<Order> PlaceOrder = HttpInboxRequest
    .matching(m -> m.method() == Method.PUT && m.uri().getPath().startsWith("/orders/"))
    .contentParser(HttpInbox.jsonParser(Order.class))
    .deduplicateOn(parseMessageId("PUT /orders/(.*)", 1))
    .authorizer(HttpInbox.bearerToken(verifier, "orders"))
    .process(OrderPlaced, Orders, RoutedRequest::body, newEntity())
    .build("PlaceOrder", UUID.fromString("..."));
```

<object data="../images/com.github.thxmasj.backend.http.inbox.PlaceOrder.svg" type="image/svg+xml"></object>

[Open the PlaceOrder diagram in full size](images/com.github.thxmasj.backend.http.inbox.PlaceOrder.svg)

| Setting           | Required | What it does                                                                                     |
|-------------------|----------|--------------------------------------------------------------------------------------------------|
| `matching`        | Yes      | Tells which requests are of this type, e.g. by method and path                                    |
| `contentParser`   | Yes      | Parses the content, or `noContent()` to ignore it. Invalid content is rejected as an invalid request |
| `process`         | Yes      | The event type the request triggers, the entity type and the entity, e.g. `newEntity()` or `parseEntityId(...)`, and the event's data, which an event without data leaves out. Repeated with a content predicate for [content routing](#content-routing) |
| `deduplicateOn`   | No       | The id of the request, by which a retried request is recognised. Without it, nothing is deduplicated, and the request can't be rolled back |
| `authorizer`      | No       | Authorizes the request, e.g. with a bearer token (see [access tokens](http.md#access-tokens))     |
| `response`        | No       | A response of the application of its own, made from a `ResponseEventType` the application triggers |
| `normalizer`      | No       | Normalizes a request before it is compared with an earlier request with the same message id       |
| `rollback`        | No       | Requests rolling back a request by its message id, with an authorizer of their own if the request has one. Needs `deduplicateOn`, see [rollback](#rollback) |
| `masking`         | No       | What of the requests and responses is masked in the event log, besides the credentials every request masks, see [masking](#masking) |
| `notStored`       | No       | Neither the requests nor their routing are stored, see [requests not stored](#requests-not-stored). Not with `deduplicateOn` |

`HttpInbox.jsonParser(type)` parses JSON content strictly, failing on unknown properties. `HttpInbox.jsonParser(type,
true)` also checks the content against its Bean Validation constraints, such as `@NotBlank`, and rejects content that
breaks them. Classes generated from an OpenAPI description, e.g. by OpenAPI Generator with `useBeanValidation`, express
the description's constraints so. The checks take Hibernate Validator, which the HTTP modules don't depend on, as every
application that parses JSON content would otherwise compile it into its native image. An application that checks
constraints adds `org.hibernate.validator:hibernate-validator`, and `requires org.hibernate.validator` to its
`module-info.java` if it has one. Without it, `jsonParser(type, true)` fails when the inbox requests are created, so the
constraints are never ignored unnoticed. Hibernate Validator reads the constraints by reflection, so a native image
needs reachability metadata for the constrained classes, as for Jackson, and may need some for Hibernate Validator; see
[reachability metadata](hello-world.md#reachability-metadata) for how to check it. The responses of the [outbox](outbox.md) are parsed alike by `JsonResponseValidator`,
which checks constraints if created with `validate` true.

`HttpInbox.of(requests)` creates the inbox of the requests. Its `entityTypes()` are the inbox's own, the inbox
requests and `RequestRouting`, to create the state machine with. The state machine also runs the entity types their
transitions trigger events on, i.e. the entity types of the application the requests are processed on, and in turn the
entity types those trigger events on, e.g. outbox requests. Among them are `MessageIds`, if an inbox request claims a
message id or a one-time id, and `RequestIndex`, if an inbox request is stored, so an inbox whose requests store
nothing runs without them. The transport, e.g. the
[HTTP server](http.md#the-http-server), is given the inbox too, and passes it the requests it receives.

## Routing

A `RequestRouting` entity is created for every request, of the inbox's `requestRouting()`, and routes it to a new
entity of the first inbox request matching it. Its transitions depend on the inbox requests, so each inbox has a
routing entity type of its own, and starting a request on it takes the inbox's `trigger()`. The inbox requests give
their responses to the routing entity type of the session, whichever inbox it is of. The routing entity types of all
HTTP inboxes have the same id, so a state machine runs one HTTP inbox, while the inbox of another transport has a
routing of its own name and id, and runs next to it. A `RequestRouting` entity is an [entity of the session only](entities.md#events-and-entities-not-stored):
it is not stored, as the inbox request stores the request and the response, but it is found by every transaction of
the session of the request, e.g. the one of the callback of an outbox request which the application answers in. A
request no inbox request matches is rejected as invalid, and not stored either. The inbox request validates the
request: its content, message id, authorization and the entity it selects. If it is valid, the inbox request triggers
the event on the application's entity and waits for the application to respond.

The inbox gives every request a correlation id, which the events and transactions of the request are logged with (see
[monitoring](monitoring.md)). The transport takes it from the request, e.g. from a header of an
[HTTP request](http.md#correlation-ids), and generates one prefixed with `SYS-` for a request without one.

## Responses

The application responds by triggering a reply event type on the inbox request: `RequestCompleted`,
`InvalidRequestCompleted` or `FailedRequestCompleted`, which every inbox has, or a `ResponseEventType` of its own that
the inbox request has a `response` for. The transport gives the client the reply, e.g. as an
[HTTP status code](http.md#responses). It doesn't know which inbox request triggered it, since several can trigger the
same event, so it triggers the response on `HttpInbox.Request`, the group of all inbox requests, identified by the
[session](sessions.md). The state machine takes it to the inbox request of the session:

```java
.trigger(RequestCompleted).with(d -> tuple("Order placed", d)).on(HttpInbox.Request).identifiedBy(entityIdFromSession())
```

The response goes back to the `RequestRouting` entity, which the transport sends to the client, as the application gave
it rather than as it is stored, which may be [masked](#masking). A response of `FailedRequestCompleted` is an event of
[severity](monitoring.md#severity) `Error`.

An inbox request declares the custom responses its own processes give, and no others. The inbox checks this per request,
when its `entityTypes()` are first asked for, e.g. by the state machine, rather than when it is created, so that the
inbox may be a constant declared before the entity types of the application. It starts from the event of each process on
its entity type, and follows, through the entity types triggered on:

- the transitions taken on that event, in any state, with every transition they may choose, as which one is taken is
  decided at runtime;
- the events those transitions trigger at once on other entities, which are calculated in the same session, followed
  in the same way.

The event types triggered on `HttpInbox.Request` along the way are the responses the request may get. Each must be
`RequestCompleted`, `InvalidRequestCompleted`, `FailedRequestCompleted` or one the request has a `response` for.
Otherwise the check fails, naming the request, the response and the event giving it, rather than leaving the response
to be rejected when it is given. A request on an entity type shared with other requests only declares the responses
its own events lead to.

Delayed triggers (`after(..)`), conditional triggers, reversals and actions such as sending an outbox request are not
followed, as what they lead to is calculated later. A response given that way, e.g. by the callback of an outbox
request, is not checked in advance. It is rejected when it is given, if the request doesn't take it.

If a function the inbox request is given throws an exception, e.g. its content parser, or its normalizer when a
retried request is compared with the first one, the transition fails and nothing of it is stored. The request is
answered as failed, and the state machine tells its `Listener` of the [failed transition](monitoring.md#the-lines),
which `JsonLinesListener` writes as an error. The same goes for a transition of the application the request triggers.
A request the client got wrong is better answered with an invalid `Validated` or a refused `Authorization`, which give
the reason.

## Deduplication

Requests carrying a message id are deduplicated through the `MessageIds` id entity type: a retried request gets the
response of the first one, also if the application rejected it, without triggering anything again. A message id is
the client's: the authorized subject and the id, or the id alone without an authorizer. All inbox requests share
`MessageIds`, those of every inbox and transport in the state machine, so a client can use a message id once, for one
request of one type. The message ids of requests without an authorizer must be unique across all the inboxes, of
every transport: an HTTP request and a broker message with the same id, both without an authorizer, are of the same
message id, so the later one is rejected as a conflict. A request with the message id of an
earlier request it differs from, of the same or another inbox request, is rejected as invalid with the detail
`Conflict`, and so is a request with the message id of a request still being dispatched. The requests of an inbox
request without `deduplicateOn` are not deduplicated: each one is dispatched to the application, also when it
repeats an earlier one.

### Credentials used once

An authorizer may authorize a request by a credential which may be used once, e.g. a
[DPoP proof](http.md#dpop-bound-access-tokens), with `Authorization.authorizedOnce(subject, oneTimeId, reused)`: the
subject, the id of the credential, and the refusal of a request using it again. Such an authorizer is an `Authorizer`
which says so, as `HttpInbox.dpopToken` and `HttpInbox.accessToken` are, or a function made one with
`Authorizer.once(authorizer)`. Only the inbox requests of such authorizers have the transitions which claim the ids,
and a request authorized once by another authorizer fails, rather than being let through with its id unclaimed.

A valid request so authorized claims the id as `Authorization id claimed`, on the `MessageIds` entity of the request,
before its message id. A request whose credential an earlier request has claimed is answered with the refusal, as
`Request rejected as replayed` of severity `Warning`, without being dispatched. The ids share `MessageIds` with the
message ids, of other types of events, so an id is claimed once among all the inbox requests. A retry of a
deduplicated request comes with a new credential, which it claims, and then gets the response of the first request, as
the masked headers of a request, which carry the credentials, aren't compared.

A rollback authorized so claims its id the same way, on the `MessageIds` entity of the request it rolls back, before
it is handled, so a rollback replayed with its credential, or with that of the request, is refused, and the request
stays as it was. A retry of a rollback with a new credential gets the response of the first rollback. The routing
authorizes a rollback to find the request it rolls back, and the entity of the request authorizes it once more, before
the claim: a rollback refused by then, e.g. as its DPoP proof has expired since it was routed, is answered with the
refusal, and the request stays as it was.

## Content routing

The requests to one endpoint can trigger different events, by their content. An inbox request then has several
processes, each chosen by a predicate on the parsed content, given with `when(description, predicate)`. The content is
parsed once, the processes are tried in the order they are given, and the first one whose predicate matches is taken. A
request matching none is rejected as invalid with the detail `No process for the content`. A process without a
predicate takes any content, so it can only be the last one, as a default.

Each process has its own event type, entity type, input and entity selector, while `deduplicateOn`, the
authorizer and the normalizer are those of the endpoint. Here the result of an enrolment activates the payment token
it is about, or rejects it, by its status:

```java
HttpInboxRequest<EnrolmentResult> EnrolmentResultReceived = HttpInboxRequest
    .matching(m -> m.requestLine().matches("POST /enrolments"))
    .contentParser(HttpInbox.jsonParser(EnrolmentResult.class))
    .deduplicateOn((_, result) -> valid(result.messageId()))
    .process(
        when("status == Accepted", result -> result.status() == EnrolmentStatus.ACCEPTED),
        Activate, PaymentToken, RoutedRequest::body, (_, result) -> entityId(result.tokenReference())
    )
    .process(
        when("status == Rejected", result -> result.status() == EnrolmentStatus.REJECTED),
        Reject, PaymentToken, (_, result) -> entityId(result.tokenReference())
    )
    .build("EnrolmentResultReceived", UUID.fromString("..."));
```

<object data="../images/com.github.thxmasj.backend.http.inbox.EnrolmentResultReceived.svg" type="image/svg+xml"></object>

[Open the EnrolmentResultReceived diagram in full size](images/com.github.thxmasj.backend.http.inbox.EnrolmentResultReceived.svg)

The diagram shows the choice: a `Request dispatched [status == Accepted]` and a
`Request dispatched [status == Rejected]`, each triggering its event. A single process can have a predicate too, e.g.
to reject an authentication response with an error as invalid. As the request has no authorizer, nothing can refuse it, so it has
no `Request rejected as unauthorized` transition, which `PlaceOrder` has.

## Rollback

An inbox request with a `rollback` takes the requests the rollback's matcher matches as rollbacks of the request with
the message id the rollback's `deduplicateOn` gives, e.g. a `DELETE` with the id of an earlier `PUT`. Only an inbox
request with `deduplicateOn` can have a rollback, as a request is found by its message id: `rollback` is a method of the
builder `deduplicateOn` returns. Here `PlaceOrder` is rolled back by a `DELETE` with the id of the order:

```java
HttpInboxRequest<Order> PlaceOrder = HttpInboxRequest
    .matching(m -> m.method() == Method.PUT && m.uri().getPath().startsWith("/orders/"))
    .contentParser(HttpInbox.jsonParser(Order.class))
    .deduplicateOn(parseMessageId("PUT /orders/(.*)", 1))
    .authorizer(HttpInbox.bearerToken(verifier, "orders"))
    .process(OrderPlaced, Orders, RoutedRequest::body, newEntity())
    .rollback(Rollback
        .matching(m -> m.method() == Method.DELETE && m.uri().getPath().startsWith("/orders/"))
        .noContent()
        .deduplicateOn(parseMessageId("DELETE /orders/(.*)", 1))
        .authorizer(HttpInbox.bearerToken(verifier, "orders")))
    .build("PlaceOrder", UUID.fromString("..."));
```

<object data="../images/com.github.thxmasj.backend.http.inbox.PlaceOrderWithRollback.svg" type="image/svg+xml"></object>

[Open the PlaceOrder diagram in full size](images/com.github.thxmasj.backend.http.inbox.PlaceOrderWithRollback.svg)

The rollback is built like the inbox request, starting with `Rollback.matching(...)`:

| Setting         | Required               | What it does                                                                                       |
|-----------------|------------------------|----------------------------------------------------------------------------------------------------|
| `matching`      | Yes                    | Tells which requests are rollbacks of a request of this type, e.g. by method and path               |
| `contentParser` | Yes                    | Parses the content of a rollback, or `noContent()` to ignore it. Invalid content is rejected as invalid |
| `deduplicateOn` | Yes                    | The message id of the request rolled back, from e.g. the path or the content, the same one the request's `deduplicateOn` gives. An invalid one is rejected as invalid |
| `authorizer`    | If the request has one | Authorizes the rollback                                                                            |
| `normalizer`    | No                     | Normalizes a rollback before it is compared with the first rollback of the request                 |

A rollback goes to the entity of that request, which rolls back the events the request caused on the application and
responds with `Rolled back`. A rollback of a request not received yet is answered with `Nothing to roll back`, and
takes the message id, so that the request is rejected as unprocessable if it arrives later.

A rollback finds the request, and the request finds the events to roll back, through the event logs of the entities
involved. Here a `DELETE /orders/42` rolls back the `PUT /orders/42` of the `PlaceOrder` inbox request, whose process
placed an order. Each entity is a box, like a class in a class diagram, with the name of its entity type, and the kind
of entity as a stereotype unless it is a plain entity type, over its events, the oldest on top. The `MessageIds`
entity has the same entity id as the `PlaceOrder` entity. An event in italics, with a dashed border, is not stored: it
leads to a choice, of which only the event of the chosen transition is stored, or is of an entity of the session only,
a box with a dashed border, as the `RequestRouting` entities are. Solid arrows are triggers, and dashed arrows the
event references:

<object data="../images/com.github.thxmasj.backend.http.inbox.Rollback.svg" type="image/svg+xml"></object>

[Open the rollback diagram in full size](images/com.github.thxmasj.backend.http.inbox.Rollback.svg)

1. Each request is received by a `RequestRouting` entity of its own, of the session only, which routes it to its
   inbox request.
2. A valid request claims its message id, the subject and the id its `deduplicateOn` gives, on the `MessageIds` entity
   with the same entity id as the request's own entity, unless an earlier request or rollback has claimed it.
3. The process of the request triggers its event on the application, here `Order placed` as event `n` of the order.
   `Request accepted` keeps an `EventReference` to it: the entity id of the order and the event number. The application responds by
   triggering `Request completed`, which gives the response to the `RequestRouting` entity of the request.
4. A rollback is routed to the entity which claimed the message id its `deduplicateOn` gives, and there takes the
   `EventReference` of `Request accepted`. It triggers `Events rolled back` on the entity referred to, rolling it back
   to the event before the one referred to, `n − 1`. `Rollback request accepted` refers to that rollback event, and
   claims the message id for the rollback.

The events rolled back stay in the event log, but are no longer effective: the state of the order, and everything read
from its log, is as it was after event `n − 1`. This includes events after `n` which the request did not cause, so the
application decides, by its transitions on `Events rolled back`, in which states of the entity a rollback is accepted.

A request is rolled back once. A rollback repeated after the first one, which has the same message id, is compared with
the first one as a request is: equal after normalizing, it is a retry and gets the response of the first one in both
cases, and otherwise it is a second rollback, which is rejected as invalid with `Conflict`. Without a normalizer, a
rollback is compared as it is, headers included, so a retry must be sent as it was. A normalizer which removes e.g. the
date and tracing headers lets a retry differ in them, and one which keeps e.g. `X-Correlation-Id` tells a second
rollback by it.

A rollback has content of its own, of a type of its own, which its `deduplicateOn` and `authorizer` read. The message
id can be in the content instead of the path, e.g. a reversal posted with the id of the order:

```java
.rollback(Rollback
    .matching(m -> m.requestLine().equals("POST /order-reversals"))
    .contentParser(HttpInbox.jsonParser(OrderReversal.class))
    .deduplicateOn((_, reversal) -> valid(reversal.orderId()))
    .authorizer(HttpInbox.bearerToken(verifier, "orders")))
```

As the content of a rollback isn't the request's, the authorizer of the request isn't used for it. A request with an
authorizer takes a rollback with an authorizer of its own, and a request without one a rollback without one. The
message id of a request is the authorized subject's, so the rollback is of the request the same subject sent: another
subject's rollback with the message id has nothing to roll back. The message ids of all inbox requests share
`MessageIds`, but a rollback only finds requests of its own inbox request: the message id of another type of request
has nothing to roll back. The processes of an inbox request with a rollback must have the same entity type, which the
rollback rolls the events back on.

## The requests of an entity

An accepted request is indexed by the entity of the application its event was triggered on: the inbox request gets an
index event `Process referenced` of the index entity type `RequestIndex`, `InboxIndex.Index`, with the entity id of the
application's entity as key. The inbox requests of an entity are thereby found by its entity id, as its
[outbox requests](outbox.md#finding-the-requests-of-a-process) are by the `Process referenced` of the outbox, e.g. by
the [backoffice](backoffice.md). The state machine runs `RequestIndex` if an inbox request is stored.

## Keeping secrets and bulky data out of the event log

The inbox stores every request it routes, and every response it gives, in the event log of the inbox request. Some of
it is better left out: credentials, e.g. a session cookie, an authorization code, an ID token or a client secret, bulky
or derived data, e.g. an HTML page rendered from other entities, and requests of no interest, e.g. for static files or
health checks. Rather than handling them in front of the inbox, an inbox request can mask what it stores, or not store
its requests at all, so the work is done in transitions, which are tested, drawn in the state diagrams and recorded.
The application's own events can be kept out of the event log the same way (see
[events and entities not stored](entities.md#events-and-entities-not-stored)).

### Masking

Every inbox request masks the credentials of the requests it stores and of the responses it gives, and `masking` adds
what else is masked, of requests and of responses apart. What can be masked is the transport's, e.g. the headers, query
parameters and form fields of [HTTP](http.md#masking-in-an-inbox).

What is masked is replaced by `***` in the event log. The transitions see the whole request: the content parser, the
authorizer and the process read what is masked, and the application's response is sent to the client as it gave it.
What is masked of responses doesn't count as masking more of the requests, so masking e.g. a header of the responses
leaves a request free to be deduplicated.

As the event log only has the masked request, a retried request with the same message id is compared with the first
one after masking both: a retry may differ from the first request in its credentials, e.g. in a refreshed access token.
An inbox request which masks more of its requests than their credentials, e.g. a query parameter, can't have
`deduplicateOn`, which `build` refuses, as a request differing from the first one in what is masked couldn't be told
from a retry. As the credentials aren't compared, it is the authorizer which tells clients apart: with one, the message
id is the authorized subject's, so another client's request with the same id is of another message id. Without an
authorizer, e.g. when the process checks a token itself, the message ids are shared by all clients, and another client
sending a request with the message id and the content of an earlier one gets its response. Authenticate the requests
of a deduplicated inbox request with an authorizer, unless its clients may share their responses.

A retry gets the response of the first one as stored, which can't give what is masked of it. So an inbox request which
masks the content of its responses can't have `deduplicateOn`, which `build` refuses, and a retry of a request whose
first response has something else masked, e.g. a `Set-Cookie` header, is rejected as a conflict with the detail
`The response of the first request can't be repeated, as it is masked`, rather than given `***`, which the client
would take as the value. A request whose response has a credential the client may need again, after a retry, is better
not deduplicated. Encrypting such responses instead, so a retry could get them, is
[#304](https://github.com/the-backend-project/backend/issues/304).

The monitoring writes no data of the events, and the [backoffice](backoffice.md) shows what is masked as `***`.

### Requests not stored

An inbox request with `notStored()` doesn't store its requests: it is an entity type which is not stored, e.g. an
`HttpInboxRequest.NotStored`, so its requests, like their `RequestRouting` entities, are [entities of the session
only](entities.md#events-and-entities-not-stored). The event its process triggers on the application is stored if it is
of a stored type, so a request not stored can still change an entity which is. It suits requests for static files and
health checks, pages rendered from other entities, and the like:

```java
HttpInboxRequest<Void> HealthCheck = HttpInboxRequest
    .matching(m -> m.requestLine().equals("GET /health"))
    .noContent()
    .notStored()
    .process(HealthChecked, Status, HttpInboxRequest.newEntity())
    .response(HealthReported, c -> ok(c.input()))
    .build("HealthCheck", UUID.fromString("..."));
```

A request not stored is found by the transactions of its [session](sessions.md#sessions) only, so:

- it can't be deduplicated, as a retry is recognised by the first request stored, so `deduplicateOn` is refused, and
  without it there is no `rollback`;
- the application must respond in the session of the request, e.g. by the callback of an outbox request, but not by a
  delayed or conditional trigger, which fires in a session of its own. An `AtMostOnce` request which is
  [not stored](outbox.md#requests-not-stored) either, e.g. one fetching what a page is rendered from, keeps the whole
  session out of the event log, if its inflight timeout is at least a second shorter than the response timeout of the
  listener (see [Timeouts of the inbox and the outbox](outbox.md#timeouts-of-the-inbox-and-the-outbox));
- it is not indexed by the entity of the application, as the [requests of an entity](#the-requests-of-an-entity) are.

The events of a request not stored are still told the listener, and the [monitoring](monitoring.md#the-lines) writes
them with `"stored":false`.

An application whose inbox requests are all not stored, and whose entities are of the session only too, stores nothing,
and can run on a [state machine without a database](databases.md#a-state-machine-without-a-database).

### Requests which aren't authenticated

A request whose sender isn't authenticated is best not stored: anyone can send it, as many times as they like, so
storing it lets anyone fill the event log, and what it carries, e.g. a secret sent where it shouldn't be, is of no use
to keep. Answer it at once instead, by an inbox request with `notStored()` which matches a request without the
credentials it needs, and refuses it as the standard of the endpoint says, e.g. RFC 6749 or RFC 6750. Its refusal is
still told the listener, so the [monitoring](monitoring.md#the-lines) sees attempts to guess a secret. Store a request
once its sender has given credentials to check, so that what an authenticated client did, or tried, is in the event
log.

The exception is state which must outlive the session, which can only be stored: a sign-in begun before the user is
authenticated, e.g. that of the [backoffice](backoffice.md#signing-in) or the authorization
request of the
[identity provider](https://github.com/the-backend-project/identity-provider/blob/main/docs/identity-provider.md#signing-users-in), must be found again when the user returns.

An inbox request with an authorizer stores a request which the authorizer refuses, as it does every request it routes,
so a request with credentials that are wrong, e.g. an expired access token, is stored, without the credentials, while one
without credentials is answered before it reaches the inbox request.

## State diagrams

`RequestRouting` routes a request to the inbox request matching it. The diagram is of an inbox with one inbox request,
`PlaceOrder`, which can be rolled back. A `RequestRouting` entity is of the session only, so its events are named in
italics, as [events not stored](diagrams.md#state-diagrams-of-entity-types) are:

<object data="../images/com.github.thxmasj.backend.http.inbox.RequestRouting.svg" type="image/svg+xml"></object>

[Open the RequestRouting diagram in full size](images/com.github.thxmasj.backend.http.inbox.RequestRouting.svg)

The states of an inbox request, which the diagram of `PlaceOrder` with its rollback, under the
[rollback](#rollback) example, has all of:

| State         | Meaning                                                                                                   |
|---------------|-----------------------------------------------------------------------------------------------------------|
| `Dispatched`  | The request is dispatched to the application, which hasn't responded yet                                   |
| `Rejected`    | The application rejected the request, or the message id is taken by another or a rolled back request       |
| `Completed`   | The request is answered, also if it was invalid or refused                                                 |
| `RollingBack` | A rollback of the request is received, and its events on the application are being rolled back             |
| `RolledBack`  | The request is rolled back                                                                                 |
| `RejectedRollbackFromDispatched`, `RejectedRollbackFromCompleted` | The application rejected the rollback                  |

The rollback states are only there for an inbox request with a `rollback`.

## Transports

The inbox is typed on the messages it receives, `M`, the replies it gives them, `R`, and the refusals of its
authorizers, `F`. HTTP receives `HttpRequest`s and replies with `HttpResponse`s; [Kafka](kafka.md) receives records and
replies with nothing the sender sees. A transport gives transport-inbox:

| What                     | What it is                                                                                          |
|--------------------------|-----------------------------------------------------------------------------------------------------|
| `InboxEventTypes`        | The event types of the inbox requests, made once with `InboxEventTypes.of(messageType, replyType, refusalType)` from the data types the messages, replies and refusals are stored with. They have the same names and ids for every transport |
| `Replies`                | Creates the reply of each kind: `Accepted`, `Invalid`, `Rejected`, `Failed` and `Unrepeatable`, and the reply of a refusal |
| `RequestDefinition`      | What an inbox request is made of: its entity type, the matcher of its messages, its checks (content parser, `deduplicateOn`, authorizer and the routes of its processes), its processes, normalizer, replies of its own, rollback and masking |
| `InboxTransport`         | The event types and replies of the transport, the reason it gives the application when a request is rolled back, e.g. `HTTP request`, and the hint the check of the replies gives when a request doesn't take one, in the terms of the transport's builder |
| `InboxRequest`           | The interface of the entity type of an inbox request, which a `RequestDefinition` takes, as `HttpInboxRequest` implements it. The check of the replies stops at an inbox request of any inbox, whose replies are its own |

`InboxTransitions.of(definition, transport)` makes the transitions of an inbox request, and `InboxRouting` the entity
type routing the messages to the inbox requests, with the name and id the transport gives it, e.g. `RequestRouting`
for HTTP. Each transport gives its routing an id of its own, so that the inboxes of several transports run in one state
machine. `checkReplies()` checks the replies of the inbox requests (see [responses](#responses)). A transport gives its users a builder in its own concepts, as `HttpInboxRequest` does
with requests and responses, which makes the `RequestDefinition`. `RequestDefinition` refuses a request the transitions can't
be made of: one without a process, with a process without a content predicate before the last one, with a process
described in diagrams without having a content predicate or the other way round, not stored but
deduplicated, or with a rollback while it isn't deduplicated, has processes of more than one entity type, or has an
authorizer without the rollback having one, or the other way round.

A transport with no replies to send, e.g. a message broker, still records what became of each message, with
`OutcomeReplies`: its replies are `Outcome`s, accepted, rejected or failed, with a reason, stored with a data type the
transport gives. A message the application accepted is accepted, one it failed to process failed, and one which is
invalid, refused, rejected by the application or an unrepeatable retry is rejected. Every outcome is stored with the
message, and a retried message gets the outcome of the first one, as a retried HTTP request gets its response, so the
transport acknowledges a message with any outcome, failed included: receiving it again would only give the same outcome.
It receives a message again when it has no outcome, e.g. as its transaction failed and nothing of it was stored, as
[Kafka](kafka.md#the-consumer) does.
