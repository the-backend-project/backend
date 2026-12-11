# HTTP outboxes

An application sends requests to other systems through outboxes. An outbox is an entity type whose entities are the
requests sent, so every request has a state and an event log of its own, stored in the same database as the entities
of the application.

An outbox delivers its requests either at least once (`AtLeastOnce`) or at most once (`AtMostOnce`). Which one fits
depends on what the receiver can tolerate: a duplicate, or not knowing whether the request arrived.

What makes an outbox reliable has nothing to do with HTTP, so it is in a module of its own, messaging-outbox, which
sends its messages with any [transport](#other-transports), e.g. a message broker. The HTTP outbox of the http-outbox
module is that outbox with HTTP requests as its messages, HTTP responses as their replies and an `HttpClient` as its
transport. This page describes it, and the outbox in general, as most of it applies to any transport.

## The transactional outbox pattern

A transition sending a request to another system has two things to do: store the new state of the entity, and send
the request. They can't be done atomically, since the database and the other system don't share a transaction:

* If the request is sent first and the transaction then fails, the other system has acted on a request the
  application has no record of.
* If the transaction is committed first and the instance then stops before sending, the application believes it
  has sent a request which never left.

The transactional outbox pattern solves this by storing the request in the database, in the same transaction as the
change causing it, and sending it afterwards. The state machine does this for every outbox request:

1. The transition of the application triggers `Request dispatched` on a new entity of the outbox, with the request
   message as data. The outbox request is stored in the same transaction as the event of the application. If the
   transaction fails, nothing is sent.
2. The same transaction stores a delayed trigger, `TimeoutExpired`, after the inflight timeout of the outbox, and
   the action sending the request.
3. After the transaction is committed, the action sends the request. Its outcome is fed back to the outbox request as an
   event, in a transaction of its own: `Reply received` with the response, `ConnectionFailed` if the connection
   couldn't be made, `NotSentInTime` if the inflight timeout had passed already before the request was to be sent,
   `SendNotScheduled` if sending it couldn't be scheduled, as the instance is overloaded or shutting down,
   `NoAccessToken` if no access token could be had for it, `ConnectionDropped` if the connection broke after it was
   made, e.g. as the other system closed it before the whole response came, `TimeoutExpired` if no response came in
   time, as the HTTP client timed out or the inflight timeout passed, which cancels the request, or `SendFailed` if
   the send failed otherwise, e.g. as the HTTP client threw an exception. `ConnectionFailed`, `NoAccessToken` and
   `ConnectionDropped` are the failures of HTTP, in `HttpEventTypes`, and the others those of every outbox, in
   `EventTypes` of messaging-outbox. The outbox request moves on by its
   inflight timeout at the latest. The delayed `TimeoutExpired` is for an instance which stops before the action gives
   its outcome: whichever is stored first wins, and the other is dropped. A request whose inflight timeout had passed
   when its transaction was committed, e.g. as the transaction took that long, isn't sent, and its `NotSentInTime` races
   the delayed `TimeoutExpired`, which is due already and may be fired first by any instance, so such a request ends up
   either way. Until then, an event which the state of the outbox request rejects is tried again. So is one which the
   state of the entity that dispatched it rejects, as long as the dispatch was its last event, if a response may trigger
   a callback on it, such as the success callback (see [Processing an event](entities.md#processing-an-event)).
4. The outbox request triggers an event on the entity which dispatched it, e.g. with the response.

```mermaid
sequenceDiagram
    participant app as Application entity
    participant outbox as Outbox request
    participant db as Database
    participant remote as Other system
    app->>outbox: Request dispatched
    outbox->>db: Store both events and the timeout, in one transaction
    outbox->>remote: HTTP request, after the commit
    remote-->>outbox: HTTP response
    outbox->>db: Store the response
    outbox->>app: Callback, e.g. with the response
```

Since the request is stored before it is sent, the application always knows which requests it has started. What it can't
know is whether a request whose response never came was received: the instance may have stopped before sending it, the
connection may have broken, or the other system may have handled it without the response getting back. A broken
connection moves the request on with `ConnectionDropped`, and another failure of the send with `SendFailed`. No
response in time moves it on with `TimeoutExpired`: the outcome of the action, or, if the instance stopped, the delayed
trigger, fired by any instance. A request which certainly wasn't sent moves on with an event which tells why:
`ConnectionFailed` if the connection couldn't be made, as the host is unknown or unreachable, the connection was
refused, another I/O failure came before the request was started, e.g. of the TLS handshake (which only the
`NettyHttpClient` can tell, so with the `JdkHttpClient` such a failure is taken to have come after it), or no connection
was free in the pool of the `NettyHttpClient`, `NoAccessToken` if the `NettyHttpClient` has no access token for it which
hasn't expired by shortly before the inflight timeout, as its `AccessTokenSupplier` hasn't fetched one yet or the one it
fetched last has expired before it fetched the next one, `SendNotScheduled` if sending it couldn't be scheduled, as the
instance is overloaded or shutting down, or `NotSentInTime` if the inflight timeout had passed before the request was to
be sent, e.g. as the transaction dispatching it took that long. In the last case the delayed `TimeoutExpired` is due
too, and moves the request on instead if it is fired first. What happens next is the delivery semantics of the outbox.

## Delivery semantics

| Outbox        | A request whose outcome is unknown is | The receiver must                    | Failures are handled by                         |
|---------------|---------------------------------------|--------------------------------------|-------------------------------------------------|
| `AtLeastOnce` | Sent again, after a backoff           | Tolerate duplicates, e.g. by an id   | Retrying until the attempts run out             |
| `AtMostOnce`  | Never sent again                      | Nothing                              | The application, e.g. by rolling the request back |

`AtLeastOnce` fits requests that are idempotent at the receiver, such as notifications carrying a message id, and
rollbacks. `AtMostOnce` fits requests that must not be repeated, such as authorising a card payment, where a duplicate
would reserve the amount twice. The outcome of an `AtMostOnce` request can be left unknown; the application then
decides what to do, e.g. roll the request back by a reversal, which is itself sent `AtLeastOnce`.

## AtLeastOnce

An `AtLeastOnce` request is sent again after a backoff when it has no response, or a response the receiver may give a
different answer to on a new attempt, until it is accepted or its attempts run out:

```mermaid
stateDiagram-v2
    [*] --> InFlight: Request dispatched
    InFlight --> Accepted: Response, accepted
    InFlight --> Compensating: Not sent, connection<br>dropped, timeout<br>or send failed,<br>transient rejection<br>or invalid response,<br>attempts available
    Compensating --> InFlight: Request redispatched, after the backoff
    InFlight --> Dead: Permanent rejection
    InFlight --> Dead: Attempts exhausted
    Accepted --> InFlight: Request redispatched, on demand
    Dead --> InFlight: Request redispatched, on demand
    Accepted --> [*]
    Dead --> [*]
```

| State          | Meaning                                                                                            |
|----------------|----------------------------------------------------------------------------------------------------|
| `InFlight`     | The request is sent, or about to be, and waits for its response                                    |
| `Compensating` | The attempt failed, and the request will be sent again after the backoff                           |
| `Accepted`     | The receiver accepted the request. The process is told by the success callback, if there is one   |
| `Dead`         | The receiver rejected the request permanently, or the attempts ran out                             |

Nothing tells the process of a request which is `Dead`. The events leading there have the
[severity](monitoring.md#severity) `Error`, so monitoring does. Once the cause is fixed, the request can be
[redispatched](#redispatching-an-accepted-or-dead-request).

The response is parsed by the content parser of the outbox, and the predicates of the outbox decide the outcome:

| Outcome of an attempt                       | Decided by                            | Next                                     |
|---------------------------------------------|---------------------------------------|------------------------------------------|
| A valid response, accepted                  | `isAccepted`                          | `Accepted`                               |
| A valid response, rejected transiently      | `isFailureTransient`                  | Retry                                    |
| A valid response, rejected permanently      | `isFailureTransient` is false         | `Dead`                                   |
| An invalid response, rejected transiently   | `isRejectedByInvalidResponse`, `isFailureByInvalidResponseTransient` | Retry     |
| An invalid response, rejected permanently   | `isRejectedByInvalidResponse`, `isFailureByInvalidResponseTransient` is false | `Dead` |
| An invalid response, not a rejection        | `isRejectedByInvalidResponse` is false | Retry                                   |
| Not sent (connection failed, not sent in time, send not scheduled, no access token), connection dropped, no response before the inflight timeout, or the send failed otherwise | | Retry |

A retry asks `isAttemptAvailable` with a `RetryContext` of when the request was dispatched, the time now and the number
of the attempt. If an attempt is available, `backoffAlgorithm` gives the delay until the request is sent again, by a
delayed trigger; otherwise the request is `Dead`. The redispatched request is the dispatched one, or what the
`repeatMessageCreator` makes of it, e.g. with a new timestamp. Like the first attempt, every redispatched attempt has
the inflight timeout.

### Redispatching an accepted or dead request

An application can send a request which is `Dead` again, e.g. from a backoffice function handling the requests given up
once the cause is fixed, or an accepted request, e.g. a simulator of a partner system repeating a callback to test how
the receiver handles a duplicate. The request is redispatched as by a retry, and is `InFlight` again: it is sent as the
`repeatMessageCreator` makes it of the dispatched request, so that the receiver gets what it would get from a retry,
such as the variant of a message a protocol expects when it is sent again. Without a `repeatMessageCreator`, it is the
dispatched request as it is stored.

A transition of the process that dispatched the request triggers `requestRedispatched()` of the dispatcher on the
request, selected by `OutboxRequest.dispatchedBy(processId)`, the request of the outbox the process dispatched last:

```java
onEvent(CallbackRepeatRequested).to(Done)
    .assemble(c -> c.entityId())
    .trigger(callbacks.requestRedispatched())
    .on(callbacks.outbox())
    .identifiedBy(OutboxRequest::dispatchedBy)
    .output()
```

The request is sent with the method, URI, headers and body of the message the `repeatMessageCreator` makes, and the
headers the forwarder adds when it sends a request. From then on, it is like any other attempt:

* It has the inflight timeout, and is retried as the predicates of the outbox decide. A retry asks `isAttemptAvailable`
  with the `RetryContext` of the request, which counts from when it was dispatched and the attempts before, so a
  request redispatched long after it was dispatched may have no attempt available.
* If it is accepted, it is `Accepted`, and the success callback tells the process, unless the request was accepted
  before, as the process has been told already.
* If the receiver rejects it permanently, e.g. as a duplicate, or its attempts run out, it is `Dead`, with the
  severity `Error`, also if it was accepted before.

A request which waits for a retry is sent right away by a redispatch on demand, and the scheduled retry is dropped. A
request which is in flight rejects it.

### Example

A notification to a merchant, which the merchant deduplicates by its id, retried every 30 seconds for a day:

```java
AtLeastOnce<HttpRequest<Notification>> notification = HttpOutbox.atLeastOnce()
    .requestPayloadType(DataType.json(Notification.class))
    .responsePayloadType(DataType.json(Receipt.class))
    .forwarder(httpClient)
    .inflightTimeout(Duration.ofSeconds(5))
    .contentParser(JsonResponseValidator.json(Receipt.class))
    .isAccepted(_ -> true)
    .isFailureTransient(response -> response.statusCode() >= 500)
    .isRejectedByInvalidResponse(d -> d.t1().statusCode() >= 400)
    .isFailureByInvalidResponseTransient(d -> d.t1().statusCode() >= 500)
    .isAttemptAvailable(retry -> retry.now().isBefore(retry.enqueueTime().plusDays(1)))
    .backoffAlgorithm(_ -> Duration.ofSeconds(30))
    .build("MerchantNotification", notificationId);
```

The diagram generated from it shows every event, including the intermediate ones of the choices above:

<object data="../images/com.github.thxmasj.backend.http.outbox.MerchantNotification.svg" type="image/svg+xml"></object>

[Open the MerchantNotification diagram in full size](images/com.github.thxmasj.backend.http.outbox.MerchantNotification.svg)

## AtMostOnce

An `AtMostOnce` request is sent once. If its outcome is unknown, it stays unknown, and the application is told so:

```mermaid
stateDiagram-v2
    [*] --> InFlight: Request dispatched
    InFlight --> Accepted: Response, accepted
    InFlight --> Failed: Not sent
    InFlight --> Failed: Response, rejected
    InFlight --> Unknown: Connection dropped,<br>timeout or send failed
    InFlight --> Unknown: Response, neither accepted nor rejected
    InFlight --> RolledBack: Rollback dispatched
    Accepted --> RolledBack: Rollback dispatched
    Unknown --> RolledBack: Rollback dispatched
    Failed --> [*]
    Accepted --> [*]
    Unknown --> [*]
    RolledBack --> [*]
```

| State        | Meaning                                                                                                   |
|--------------|-----------------------------------------------------------------------------------------------------------|
| `InFlight`   | The request is sent, or about to be, and waits for its response                                           |
| `Accepted`   | The receiver accepted the request                                                                         |
| `Failed`     | The request was not handled: it wasn't sent (see below), or the receiver rejected it                      |
| `Unknown`    | The request may or may not have been handled: no response came, or the response doesn't tell             |
| `RolledBack` | A rollback request is dispatched, to undo the request if it was handled                                   |

A request that wasn't sent is safe to treat as a failure, since it never reached the receiver: `ConnectionFailed`,
`NotSentInTime`, `SendNotScheduled` or `NoAccessToken` (see
[The transactional outbox pattern](#the-transactional-outbox-pattern)). A connection that drops, a timeout of the HTTP
client, which moves the request on at once, or a response that doesn't come before the inflight timeout, is not: the
receiver may have handled it. Neither is any other failure of the send, `SendFailed`, which is handled as a
timeout, also an exception the HTTP client throws rather than giving a `Mono`, as a client may have sent the request
before it throws.

`ConnectionFailed`, `NotSentInTime`, `SendNotScheduled` and `NoAccessToken` have the
[severity](monitoring.md#severity) `Warning`, as the other system can't be reached, the transaction dispatching the
request took longer than its inflight timeout, the instance is overloaded or shutting down, or no access token can be
had.

The process is told of all four by the callback `onNotSent`, as it can't do anything else about one than about another:
the request wasn't handled. Why it wasn't sent is the event of the outbox request, which monitoring shows by its type.
The default event, `RequestNotSent`, is only for `onNotSent`: given to another callback, e.g. `onFailure`, it would tell
a request which was sent and refused as one not sent, so the application defines an event of its own for that.

A request whose inflight timeout had passed when the transaction dispatching it was committed, e.g. as the transaction
took that long, isn't sent, so it is `Failed` by `NotSentInTime`, unless the delayed `TimeoutExpired`, which is due too,
is fired first, by any instance. Then it is `Unknown`, with `onMissingResponse`, and a rollback if the outbox has one,
although it wasn't sent. Which comes first is a race.

Every outcome has a callback, an event triggered on the entity of the process which dispatched the request:

| Outcome                                    | Decided by                            | State      | Callback                   | Default             |
|--------------------------------------------|---------------------------------------|------------|----------------------------|---------------------|
| Not sent: connection failed, not sent in time, send not scheduled, or no access token | | `Failed`   | `onNotSent`                | `RequestNotSent`    |
| Connection dropped, the timeout expired, or the send failed otherwise | | `Unknown`  | `onMissingResponse`        | `TimeoutExpired`    |
| A valid response, accepted                 | `isAccepted`                          | `Accepted` | `onSuccess`                | None                |
| A valid response, rejected                 | `isRejected`                          | `Failed`   | `onFailure`                | None                |
| A valid response, neither                  |                                       | `Unknown`  | `onValidResponseUnknown`   | None                |
| An invalid response, rejected              | `isRejectedByInvalidResponse`         | `Failed`   | `onInvalidResponseRejection` | `InvalidReplyReceived` |
| An invalid response, not a rejection       |                                       | `Unknown`  | `onInvalidResponseUnknown` | `InvalidReplyReceived`   |

The events of an `AtMostOnce` request have no [severity](monitoring.md#severity) of their own. The process is told of
the outcomes by the callbacks, and its transitions on them declare the severity which fits, e.g. a warning for an
authorisation whose outcome is unknown.

### Masking

An `AtMostOnce` request stores its request in `Request dispatched` and its response in the event of its outcome, like
every outbox request. As it is never sent again from the event log, what of it is a secret can be
[masked](http-inbox.md#masking) there, as the inbox masks its requests: every `AtMostOnce` request masks the headers
which carry credentials (`Masking.CREDENTIALS`), e.g. its `Authorization`, and `masking(...)`, after
`isRejectedByInvalidResponse`, adds what else is masked, e.g. the form fields of a token request and the body of its
response:

```java
HttpOutbox.atMostOnce()
    // ...
    .isRejectedByInvalidResponse(d -> d.t1().statusCode() >= 400)
    .masking(Masking.formFields("code", "code_verifier").andResponseBody())
    .build("TokenRequest", UUID.fromString("..."));
```

The request is sent, and its response given to the callbacks, as they are: only the events stored are masked. What
reads the request from the event log later gets it masked: a request aware content parser, which parses the response
in a later transaction, and the rollback message creator, which must create what is masked itself, e.g. take a new
access token rather than copy the request's `Authorization`, as the rollback is sent. A body which can't be read as
the payload once masked,
e.g. a masked JSON body, is stored as none. An `AtLeastOnce` request is sent again from its event log, so it can't be
masked ([#305](https://github.com/the-backend-project/backend/issues/305)).

### Rollback

An `AtMostOnce` request can have two rollback outboxes, both `AtLeastOnce`: one for rolling back a request that
was accepted, and one for rolling back a request whose outcome is unknown, e.g. a reversal of a card authorisation.
The process rolls a request back by triggering `Rollback dispatched` on it, which moves it to `RolledBack` and
dispatches a request of the rollback outbox as a new entity. A request still `InFlight` is rolled back as one whose
outcome is unknown; its response, if it comes, is then ignored.

The rollback request message is created from the data `Rollback dispatched` is triggered with and the original
request, by the rollback message creator of the dispatcher (see [dispatching](#dispatching-a-request)). Since the
rollback outbox is `AtLeastOnce`, the receiver must tolerate a duplicate rollback, as well as a rollback of a request it
never received.

### Example

An authorisation of a card payment, reversed by an `AtLeastOnce` reversal if it is accepted or its outcome is unknown:

```java
AtMostOnce<HttpRequest<AuthorisationRequest>, HttpRequest<ReversalRequest>> authorisation = HttpOutbox.atMostOnce()
    .requestPayloadType(DataType.json(AuthorisationRequest.class))
    .responsePayloadType(DataType.json(AcquirerResponse.class))
    .forwarder(httpClient)
    .processType(Payment)
    .onMissingResponse(AuthorisationUnknown)
    .contentParser(JsonResponseValidator.json(AcquirerResponse.class))
    .onSuccess(AcquirerResponded, HttpResponse::body)
    .onFailure(AcquirerDeclined, HttpResponse::body)
    .isAccepted(response -> response.body().approved())
    .isRejected(response -> !response.body().approved())
    .isRejectedByInvalidResponse(_ -> false)
    .rollbackOnAcceptedOutbox(reversal)
    .rollbackOnUnknownOutbox(reversal)
    .build("Authorisation", authorisationId);
```

The diagram generated from it:

<object data="../images/com.github.thxmasj.backend.http.outbox.Authorisation.svg" type="image/svg+xml"></object>

[Open the Authorisation diagram in full size](images/com.github.thxmasj.backend.http.outbox.Authorisation.svg)

## Dispatching a request

An outbox request doesn't create its messages, so it can be used by any process. A dispatcher pairs it with the
creator of its message, from data of the transition dispatching it. The dispatchers are of messaging-outbox, so they
are the same for every transport:

| Dispatcher                                | Outbox                    | Input of the request                        |
|-------------------------------------------|---------------------------|---------------------------------------------|
| `AtLeastOnceDispatcher`                   | `AtLeastOnce`             | The request message                         |
| `AtMostOnceDispatcher`                    | `AtMostOnce`, no rollback | The request message                         |
| `AtMostOnceWithRollbackDispatcher`        | `AtMostOnce`, rollback    | The request message                         |
| `BatchedAtLeastOnceDispatcher`            | `AtLeastOnce`             | The request message and the id of its batch |
| `BatchedAtMostOnceDispatcher`             | `AtMostOnce`, no rollback | The request message and the id of its batch |
| `BatchedAtMostOnceWithRollbackDispatcher` | `AtMostOnce`, rollback    | The request message and the id of its batch |

The message of an HTTP outbox is an `HttpRequest<RQ>`, whose body is the payload, e.g. `HttpRequest.create(POST, uri, payload)`,
which the outbox marshals with its `requestPayloadType` into the bytes sent, an `HttpRequest<byte[]>`. The callbacks
get the response the same way, as an `HttpResponse<RS>` with the payload parsed by the `contentParser`. A message as
sent or received is an `HttpRequest<byte[]>` or `HttpResponse<byte[]>`, which `HttpRequest.raw(..)` and
`HttpResponse.raw(..)` read from the data of an event, as that is typed as `Object`.

`of(...)` takes a function creating the request message from the data, and `reactive(...)` one creating it
reactively, from the data and the `DispatchContext` of the dispatching transition. A dispatcher with rollback also
takes the rollback message creator. The rollback message creator is part of the transitions of the outbox request, so
the dispatcher's `outbox()` is a copy of the outbox request with it (see `AtMostOnce.withRollback(..)`), with the same
name and id. Requests are triggered on the dispatcher's `outbox()`, which the state machine thereby runs.

```java
var authorisations = AtMostOnceWithRollbackDispatcher.of(
    authorisation,
    (Authorisation a) -> HttpRequest.create(POST, acquirerUri, new AuthorisationRequest(a)),
    (context, d) -> Mono.just(HttpRequest.create(POST, reversalUri, new ReversalRequest(d.t2().body())))
);
```

The transition dispatching the request triggers `requestDispatched()` of the dispatcher on a new entity of its outbox:

```java
onEvent(Authorise).to(Authorising)
    .assemble(c -> tuple(c.input(), DispatchContext.of(c)))
    .trigger(authorisations.requestDispatched())
    .withReactive(d -> authorisations.input(d.t2(), d.t1()))
    .on(authorisations.outbox())
    .identifiedBy(newEntityId())
    .output()
```

A process rolling the request back triggers `rollbackDispatched()` of the dispatcher on the entity of the request,
e.g. by the entity id it got back when it was dispatched.

The state machine runs the entity types the transitions of its entity types trigger events on, so the outbox request is
run because the process triggers requests on it. Its rollback outboxes and `OutboxRequest.Index`, which the requests
are indexed in (see [below](#finding-the-requests-of-a-process)), are run because the outbox request's transitions
trigger events on them.

The outbox request is built with its process entity type, `processType(Payment)`, whose transitions in turn trigger the
request on the dispatcher's outbox. A process entity type declared as a constant with `EntityType.of(name, id,
transitions)` takes care of that, as its transitions are created when the state machine first asks for them, after the
outbox requests are built. If one transition triggers on the outbox request the dispatcher was created with, and another
on its `outbox()`, the state machine finds two entity types with the same id when it is created, and fails. Trigger on
the `outbox()`.

### Clients

An outbox sends its requests with the `HttpClient` it is given as its `forwarder(...)`. The http-outbox module has two:

- `NettyHttpClient` sends them with reactor-netty, with a client `NettyHttpClientBuilder` builds, e.g. with a response
  timeout, TLS protocols and certificates. It can add an access token to every request, from an `AccessTokenSupplier`,
  which fetches it from a token endpoint and fetches it again before it expires, or HTTP Basic credentials.
- `JdkHttpClient` sends them with the HTTP client of the JDK, e.g. in a native image.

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
not headers. The inbox answers a request with a header that is invalid, e.g. whose name isn't a token or whose value
has a CR, LF or NUL, with 400 Bad Request, as RFC 9110 section 5.5 and RFC 9113 section 8.2.1 allow, rather than
repairing it. In a response, which the request may already have taken effect by, a CR, LF or NUL in a value is replaced
by a space, as RFC 9110 section 5.5 allows. `JdkHttpClient` gets the headers of a response sorted by name from the HTTP
client of the JDK, so it keeps the order of the values of a name, but not the order of the names.

`singleHeaderValue(name)` is the value of a header a message may have only once, such as `Authorization`, or null if it
has several, which the bearer token authorizer of an inbox refuses with 400 Bad Request and `invalid_request` (RFC 6750
section 3.1), as a proxy in front may have checked another one than the first. A request message must therefore not
have a header the HTTP client of its outbox adds itself, its `fixedHeaders()`, e.g. `Authorization` of a
`NettyHttpClient` with an access token or HTTP Basic credentials: the transition dispatching such a message fails, like
one whose functions throw, so it is neither stored nor sent. `JdkHttpClient` has no fixed headers, and leaves out of a
message the headers the JDK sets itself from the URI and the body, such as `Host` and `Content-Length`.

A header masked in the event log, e.g. `Cookie`, is stored with one `***` for all its values, so a retry with the same
cookies in another number of headers compares equal.

## Finding the requests of a process

Every request is indexed by the id of the entity which dispatched it, `ProcessReferenced`, and a batched request also
by the id of its batch, `BatchReferenced`. A process can thereby find its requests, select the last one it dispatched to
an outbox by `OutboxRequest.dispatchedBy(processId)`, and wait for all the requests of a
batch to complete by a conditional trigger on `OutboxRequest.requestAccepted()`, which is the same event type for
every outbox.

## Ordering

An outbox doesn't keep the order of the messages of a process. Each request is an entity of its own, sent once its
transaction has committed, and an `AtLeastOnce` request which is sent again after a failure may arrive after one the
process dispatched later. Keeping the order would mean holding every message of a process back until the one before it
is accepted or given up, so that one receiver which is down, or a message given up, would stop the rest.

A receiver which needs the messages of a process in order orders them itself. The `DispatchContext` of a request has
`eventNumber()`, the number of the event of the dispatching transition in the event log of the process, which grows
with every transition of the process. A message creator which puts it in the message, e.g. in a header, tells the
receiver where the message belongs, so that it can drop or hold back one which comes after a later one:

```java
var notifications = AtLeastOnceDispatcher.reactive(
    notification,
    (DispatchContext context, Order order) -> Mono.just(HttpRequest.create(
        POST,
        uri,
        Headers.of("Sequence-Number", String.valueOf(context.eventNumber())),
        new Notification(order)
    ))
);
```

## Other transports

The outbox of messaging-outbox, `AtLeastOnce` and `AtMostOnce`, is typed on the messages it sends, `M`. It sends them
with a `Transport<M, W>`, which gives a reply of type `W` to a message, or fails. The HTTP outbox's is an `HttpClient`
sending `HttpRequest`s and giving `HttpResponse`s; a transport for a message broker would send records and give the
broker's acknowledgement. A transport implements:

| Method                 | What it does                                                                                       |
|------------------------|----------------------------------------------------------------------------------------------------|
| `send(message, maxWait)` | Sends the message and gives its reply, or fails                                                  |
| `checked(message)`     | Fails the transition dispatching a message which can't be sent, e.g. with a header the transport adds itself |
| `notSent()`            | The event types of its failures before which the message certainly wasn't sent, e.g. `ConnectionFailed` |
| `maybeSent()`          | The event types of its failures after which the message may have been sent, e.g. `ConnectionDropped` |
| `failure(throwable)`   | The event type of a failure of `send`, one of the above, `TimeoutExpired`, or null for `SendFailed` |

The outbox handles the failures as it does those of HTTP: it sends a message again after any of them if it sends at
least once, while one sending at most once tells the process by `onNotSent` or `onNoReply`. A refusal which isn't a
failure, e.g. a broker refusing a record as too large, is a reply, which the predicates of the outbox tell apart.

A transport gives its users a builder in its own concepts, as `HttpOutbox.atLeastOnce()` does with status codes, which
builds the outbox with `AtLeastOnceBuilder.of(transport, messageType, replyType, validReplyType)` or
`AtMostOnceBuilder.of(..)` of messaging-outbox. The builder is given the data types the messages and replies are stored
with, a reply parser making a valid reply of a reply, or telling why it isn't valid, and the predicates on the replies,
such as `isAccepted`.
