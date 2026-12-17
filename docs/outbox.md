# Outboxes

An application sends messages to other systems through outboxes. An outbox is an entity type whose entities are the
messages sent, its requests, so every request has a state and an event log of its own, stored in the same database as
the entities of the application.

An outbox delivers its requests either at least once (`AtLeastOnce`) or at most once (`AtMostOnce`). Which one fits
depends on what the receiver can tolerate: a duplicate, or not knowing whether the request arrived.

What makes an outbox reliable has nothing to do with how its messages are sent, so the outbox is in a module of its
own, transport-outbox, and sends its messages with a [transport](#transports). A transport has a page of its own, on
what is particular to it:

| Transport         | Messages      | Replies        | Module                                              |
|-------------------|---------------|----------------|-----------------------------------------------------|
| [HTTP](http.md)   | `HttpRequest` | `HttpResponse` | http-outbox                                         |
| [Kafka](kafka.md) | `KafkaRecord` | `KafkaReply`   | kafka-outbox, in [transport-kafka][transport-kafka] |

[transport-kafka]: https://github.com/the-backend-project/transport-kafka

The examples on this page use the HTTP transport, whose builders, of `HttpOutbox`, call the replies responses (see
[HTTP outboxes](http.md#outboxes)).

## The transactional outbox pattern

A transition sending a message to another system has two things to do: store the new state of the entity, and send
the message. They can't be done atomically, since the database and the other system don't share a transaction:

* If the message is sent first and the transaction then fails, the other system has acted on a message the
  application has no record of.
* If the transaction is committed first and the instance then stops before sending, the application believes it
  has sent a message which never left.

The transactional outbox pattern solves this by storing the message in the database, in the same transaction as the
change causing it, and sending it afterwards. The state machine does this for every outbox request, except an
`AtMostOnce` request which is [not stored](#requests-not-stored):

1. The transition of the application triggers `Request dispatched` on a new entity of the outbox, with the message as
   data. The outbox request is stored in the same transaction as the event of the application. If the transaction
   fails, nothing is sent.
2. The same transaction stores a delayed trigger, `TimeoutExpired`, after the inflight timeout of the outbox, and
   the action sending the message.
3. After the transaction is committed, the action sends the message with the transport. Its outcome is fed back to the
   outbox request as an event, in a transaction of its own: `Reply received` with the reply, `NotSentInTime` if the
   inflight timeout had passed already before the message was to be sent, `SendNotScheduled` if sending it couldn't be
   scheduled, as the instance is overloaded or shutting down, `TimeoutExpired` if no reply came in time, as the
   transport timed out or the inflight timeout passed, which cancels the send, `SendFailed` if the send failed
   otherwise, e.g. as the transport threw an exception, or a failure of the transport's own, e.g. `ConnectionFailed`
   of HTTP if the connection couldn't be made. The failures of every outbox are in `EventTypes` of transport-outbox,
   and those of a transport on its page. The outbox request moves on by its inflight timeout at the latest. The
   delayed `TimeoutExpired` is for an instance which stops before the action gives its outcome: whichever is stored
   first wins, and the other is dropped. A request whose inflight timeout had passed when its transaction was
   committed, e.g. as the transaction took that long, isn't sent, and its `NotSentInTime` races the delayed
   `TimeoutExpired`, which is due already and may be fired first by any instance, so such a request ends up either
   way. Until then, an event which the state of the outbox request rejects is tried again. So is one which the state
   of the entity that dispatched it rejects, as long as the dispatch was its last event, if a reply may trigger a
   callback on it, such as the success callback (see [Processing an event](entities.md#processing-an-event)).
4. The outbox request triggers an event on the entity which dispatched it, e.g. with the reply.

```mermaid
sequenceDiagram
    participant app as Application entity
    participant outbox as Outbox request
    participant db as Database
    participant remote as Other system
    app->>outbox: Request dispatched
    outbox->>db: Store both events and the timeout, in one transaction
    outbox->>remote: Message, after the commit
    remote-->>outbox: Reply
    outbox->>db: Store the reply
    outbox->>app: Callback, e.g. with the reply
```

Since the message is stored before it is sent, the application always knows which messages it has started. What it
can't know is whether a message whose reply never came was received: the instance may have stopped before sending it,
the connection may have broken, or the other system may have handled it without the reply getting back. No reply in
time moves the request on with `TimeoutExpired`: the outcome of the action, or, if the instance stopped, the delayed
trigger, fired by any instance. Another failure of the send moves it on with `SendFailed`, or with a failure of the
transport after which the message may have been sent, e.g. `ConnectionDropped` of HTTP.

A message which certainly wasn't sent moves on with an event which tells why: `SendNotScheduled` if sending it
couldn't be scheduled, as the instance is overloaded or shutting down, `NotSentInTime` if the inflight timeout had
passed before the message was to be sent, e.g. as the transaction dispatching it took that long, or a failure of the
transport before which the message certainly wasn't sent, e.g. `ConnectionFailed` of HTTP. In the case of
`NotSentInTime` the delayed `TimeoutExpired` is due too, and moves the request on instead if it is fired first. What
happens next is the delivery semantics of the outbox.

## Delivery semantics

| Outbox        | A request whose outcome is unknown is | The receiver must                    | Failures are handled by                         |
|---------------|---------------------------------------|--------------------------------------|-------------------------------------------------|
| `AtLeastOnce` | Sent again, after a backoff           | Tolerate duplicates, e.g. by an id   | Retrying until the attempts run out             |
| `AtMostOnce`  | Never sent again                      | Nothing                              | The application, e.g. by rolling the request back |

`AtLeastOnce` fits messages that are idempotent at the receiver, such as notifications carrying a message id, and
rollbacks. `AtMostOnce` fits messages that must not be repeated, such as authorising a card payment, where a duplicate
would reserve the amount twice. The outcome of an `AtMostOnce` request can be left unknown; the application then
decides what to do, e.g. roll the request back by a reversal, which is itself sent `AtLeastOnce`.

## AtLeastOnce

An `AtLeastOnce` request is sent again after a backoff when it has no reply, or a reply the receiver may give a
different answer to on a new attempt, until it is accepted or its attempts run out:

```mermaid
stateDiagram-v2
    [*] --> InFlight: Request dispatched
    InFlight --> Accepted: Reply, accepted
    InFlight --> Compensating: Not sent, maybe sent,<br>timeout or send failed,<br>transient rejection<br>or invalid reply,<br>attempts available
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
| `InFlight`     | The message is sent, or about to be, and waits for its reply                                       |
| `Compensating` | The attempt failed, and the message will be sent again after the backoff                           |
| `Accepted`     | The receiver accepted the message. The process is told by the success callback, if there is one    |
| `Dead`         | The receiver rejected the message permanently, or the attempts ran out                             |

Nothing tells the process of a request which is `Dead`. The events leading there have the
[severity](monitoring.md#severity) `Error`, so monitoring does. Once the cause is fixed, the request can be
[redispatched](#redispatching-an-accepted-or-dead-request).

The reply parser of the outbox makes a valid reply of the reply, or tells why it is invalid, and the predicates of the
outbox decide the outcome:

| Outcome of an attempt                    | Decided by                                                     | Next       |
|------------------------------------------|----------------------------------------------------------------|------------|
| A valid reply, accepted                  | `isAccepted`                                                   | `Accepted` |
| A valid reply, rejected transiently      | `isFailureTransient`                                           | Retry      |
| A valid reply, rejected permanently      | `isFailureTransient` is false                                  | `Dead`     |
| An invalid reply, rejected transiently   | `isRejectedByInvalidReply`, `isFailureByInvalidReplyTransient` | Retry      |
| An invalid reply, rejected permanently   | `isRejectedByInvalidReply`, `isFailureByInvalidReplyTransient` is false | `Dead` |
| An invalid reply, not a rejection        | `isRejectedByInvalidReply` is false                            | Retry      |
| Not sent, no reply before the inflight timeout, or a failure of the send after which it may have been sent | | Retry |

A retry asks `isAttemptAvailable` with a `RetryContext` of when the request was dispatched, the time now and the number
of the attempt. If an attempt is available, `backoffAlgorithm` gives the delay until the message is sent again, by a
delayed trigger; otherwise the request is `Dead`. The redispatched message is the dispatched one, or what the
`repeatMessageCreator` makes of it, e.g. with a new timestamp. Like the first attempt, every redispatched attempt has
the inflight timeout.

### Redispatching an accepted or dead request

An application can send a request which is `Dead` again, e.g. from a backoffice function handling the requests given up
once the cause is fixed, or an accepted request, e.g. a simulator of a partner system repeating a callback to test how
the receiver handles a duplicate. The request is redispatched as by a retry, and is `InFlight` again: it is sent as the
`repeatMessageCreator` makes it of the dispatched message, so that the receiver gets what it would get from a retry,
such as the variant of a message a protocol expects when it is sent again. Without a `repeatMessageCreator`, it is the
dispatched message as it is stored.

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

The message the `repeatMessageCreator` makes is sent by the transport, as a retry is. From then on, it is like any
other attempt:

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

A notification to a merchant over HTTP, which the merchant deduplicates by its id, retried every 30 seconds for a day:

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
    InFlight --> Accepted: Reply, accepted
    InFlight --> Failed: Not sent
    InFlight --> Failed: Reply, rejected
    InFlight --> Unknown: Maybe sent,<br>timeout or send failed
    InFlight --> Unknown: Reply, neither accepted nor rejected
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
| `InFlight`   | The message is sent, or about to be, and waits for its reply                                              |
| `Accepted`   | The receiver accepted the message                                                                         |
| `Failed`     | The message was not handled: it wasn't sent (see below), or the receiver rejected it                      |
| `Unknown`    | The message may or may not have been handled: no reply came, or the reply doesn't tell                    |
| `RolledBack` | A rollback request is dispatched, to undo the message if it was handled                                   |

A message that wasn't sent is safe to treat as a failure, since it never reached the receiver: `NotSentInTime`,
`SendNotScheduled` or a failure of the transport before which it certainly wasn't sent (see
[The transactional outbox pattern](#the-transactional-outbox-pattern)). A failure of the transport after which it may
have been sent, a timeout of the transport, which moves the request on at once, or a reply that doesn't come before the
inflight timeout, is not: the receiver may have handled it. Neither is any other failure of the send, `SendFailed`,
which is handled as a timeout, also an exception the transport throws rather than giving a `Mono`, as a transport may
have sent the message before it throws.

The failures before which a message wasn't sent have the [severity](monitoring.md#severity) `Warning`, as the other
system can't be reached, the transaction dispatching the request took longer than its inflight timeout, or the
instance is overloaded or shutting down.

The process is told of all of them by the callback `onNotSent`, as it can't do anything else about one than about
another: the message wasn't handled. Why it wasn't sent is the event of the outbox request, which monitoring shows by
its type. The default event, `RequestNotSent`, is only for `onNotSent`: given to another callback, e.g. `onFailure`, it
would tell a message which was sent and refused as one not sent, so the application defines an event of its own for
that.

A request whose inflight timeout had passed when the transaction dispatching it was committed, e.g. as the transaction
took that long, isn't sent, so it is `Failed` by `NotSentInTime`, unless the delayed `TimeoutExpired`, which is due too,
is fired first, by any instance. Then it is `Unknown`, with `onNoReply`, and a rollback if the outbox has one,
although it wasn't sent. Which comes first is a race.

Every outcome has a callback, an event triggered on the entity of the process which dispatched the request:

| Outcome                                    | Decided by                 | State      | Callback                  | Default                |
|--------------------------------------------|----------------------------|------------|---------------------------|------------------------|
| Not sent                                   |                            | `Failed`   | `onNotSent`               | `RequestNotSent`       |
| Maybe sent, the timeout expired, or the send failed otherwise |         | `Unknown`  | `onNoReply`               | `TimeoutExpired`       |
| A valid reply, accepted                    | `isAccepted`               | `Accepted` | `onSuccess`               | None                   |
| A valid reply, rejected                    | `isRejected`               | `Failed`   | `onFailure`               | None                   |
| A valid reply, neither                     |                            | `Unknown`  | `onValidReplyUnknown`     | None                   |
| An invalid reply, rejected                 | `isRejectedByInvalidReply` | `Failed`   | `onInvalidReplyRejection` | `InvalidReplyReceived` |
| An invalid reply, not a rejection          |                            | `Unknown`  | `onInvalidReplyUnknown`   | `InvalidReplyReceived` |

The events of an `AtMostOnce` request have no [severity](monitoring.md#severity) of their own. The process is told of
the outcomes by the callbacks, and its transitions on them declare the severity which fits, e.g. a warning for an
authorisation whose outcome is unknown.

### Masking

An `AtMostOnce` request stores its message in `Request dispatched` and its reply in the event of its outcome, like
every outbox request. As it is never sent again from the event log, what of it is a secret can be masked there: `masking`
of the builder takes functions masking the message, the reply and the valid reply, which the transport's builder gives
in its own concepts, e.g. [the headers and form fields of HTTP](http.md#masking-in-an-outbox).

The message is sent, and its reply given to the callbacks, as they are: only the events stored are masked. What reads
the message from the event log later gets it masked: a reply parser aware of the message, which parses the reply in a
later transaction, and the rollback message creator, which must create what is masked itself, e.g. take a new access
token rather than copy the message's, as the rollback is sent. An `AtLeastOnce` request is sent again from its event
log, so it can't be masked ([#305](https://github.com/the-backend-project/backend/issues/305)).

### Rollback

An `AtMostOnce` request can have two rollback outboxes, both `AtLeastOnce`: one for rolling back a request that
was accepted, and one for rolling back a request whose outcome is unknown, e.g. a reversal of a card authorisation.
The process rolls a request back by triggering `Rollback dispatched` on it, which moves it to `RolledBack` and
dispatches a request of the rollback outbox as a new entity. A request still `InFlight` is rolled back as one whose
outcome is unknown; its reply, if it comes, is then ignored.

The rollback message is created from the data `Rollback dispatched` is triggered with and the original message, by the
rollback message creator of the dispatcher (see [dispatching](#dispatching-a-request)). Since the rollback outbox is
`AtLeastOnce`, the receiver must tolerate a duplicate rollback, as well as a rollback of a request it never received.

### Example

An authorisation of a card payment over HTTP, reversed by an `AtLeastOnce` reversal if it is accepted or its outcome is
unknown:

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

### Requests not stored

A request which only reads, e.g. for what a page is rendered from, needn't survive a crash, and storing it writes the
request, its timeout and the whole reply to the event log every time. An `AtMostOnce` request built with
`notStored()` isn't stored: it is an `AtMostOnce.NotStored`, an entity type which is not stored, so its requests are
[entities of the session only](entities.md#events-and-entities-not-stored). `AtMostOnce` promises no more than a
request which isn't stored can: it is sent once, never again, and an outcome which is unknown stays unknown.

```java
AtMostOnce.NotStored<HttpRequest<Void>> fetchArticle = HttpOutbox.atMostOnce()
    .requestPayloadType(DataType.none())
    .responsePayloadType(DataType.string())
    .forwarder(httpClient)
    .inflightTimeout(Duration.ofSeconds(2))
    .processType(Article)
    .onMissingResponse(ArticleUnavailable)
    .contentParser(response -> valid(new String(response.body())))
    .onSuccess(ArticleFetched, HttpResponse::body)
    .onFailure(ArticleUnavailable)
    .isAccepted(response -> response.statusCode() == 200)
    .isRejected(response -> response.statusCode() >= 400)
    .isRejectedByInvalidResponse(response -> response.t1().statusCode() >= 400)
    .notStored()
    .build("FetchArticle", UUID.fromString("..."));
```

None of the events of a request not stored are stored: `Request dispatched` and the event of its outcome, with the
reply, are given to the callbacks and told the listener, and the [monitoring](monitoring.md#the-lines) writes them
with `"stored":false`. The state diagrams name them in italics. There is no delayed `TimeoutExpired`, which would fire
in a session of its own: the inflight timeout is the timeout of the send, which gives `TimeoutExpired` if no reply came
by then, so the outcome is `Unknown`, with `onNoReply` (`onMissingResponse` of HTTP), within the session. The other
outcomes and their callbacks are those of a stored request. The reply parser, e.g. a content parser aware of the
request, parses the reply in the session, with the message as it was sent.

What needs the request in the event log is refused:

- rollback outboxes, as a rollback finds the request it rolls back in the event log, so the builder has no step for
  them after `notStored()`;
- `masking(...)`, as nothing is stored to mask, which `build` refuses;
- the batched dispatcher, `BatchedAtMostOnceDispatcher`, as a batch is assembled across sessions, which refuses the
  outbox request when it is created.

A request not stored isn't indexed by its process either (see [below](#finding-the-requests-of-a-process)).

#### Callbacks on stored entities

The process which dispatches a request not stored may be a stored entity, and its callbacks stored events: the
callback is stored on the process, while the request isn't. The send is an action, which runs after the transaction
dispatching the request is committed, so if the instance stops after the commit and before the outcome, no callback
comes, and nothing in the event log tells that the request was dispatched. The process stays in the state it
dispatched the request from. A process which must move on whatever happens to the request needs a way of its own to,
e.g. a delayed trigger.

#### Timeouts of the inbox and the outbox

A request not stored suits the process of an inbox request, e.g. one which is [not stored](inbox.md#requests-not-stored)
either, which responds from the callbacks in the session of the request. Its inflight timeout must then be at least a
second shorter than the response timeout of the inbox's listener, e.g. of `NettyHttpServer`, or the listener answers
504 Gateway Timeout before `onMissingResponse` can give a better answer, e.g. 502 Bad Gateway. The second leaves time
to read the request, take the action, process its outcome and respond. The listener checks it when it is created: it
refuses an action of an entity type not stored, taken in the session of a request, whose outcome may come later than a
second before the response timeout. The outcome may come as late as the action's timeout, counted from when the
outcomes of the actions before it in the session may come, so two requests not stored which a process dispatches one
after the other, each with an inflight timeout of 20 s, are refused with a response timeout of 30 s, and so are actions
which may follow each other without end, e.g. a poll taken again on each of its outcomes. It follows the session from
the request through the events triggered at once and the outcomes of actions, of the types each action declares
(`Action.outcomes()`), but not through delayed and conditional triggers, which fire in sessions of their own, or events
the application triggers itself. So a request not stored which a process dispatches later, e.g. on a delayed trigger,
or on the callback of a rollback of a request it dispatched, may take longer.

## Dispatching a request

An outbox request doesn't create its messages, so it can be used by any process. A dispatcher pairs it with the
creator of its message, from data of the transition dispatching it. The dispatchers are of transport-outbox, so they
are the same for every transport:

| Dispatcher                                | Outbox                    | Input of the request                |
|-------------------------------------------|---------------------------|-------------------------------------|
| `AtLeastOnceDispatcher`                   | `AtLeastOnce`             | The message                         |
| `AtMostOnceDispatcher`                    | `AtMostOnce`, no rollback | The message                         |
| `AtMostOnceWithRollbackDispatcher`        | `AtMostOnce`, rollback    | The message                         |
| `BatchedAtLeastOnceDispatcher`            | `AtLeastOnce`             | The message and the id of its batch |
| `BatchedAtMostOnceDispatcher`             | `AtMostOnce`, no rollback, stored | The message and the id of its batch |
| `BatchedAtMostOnceWithRollbackDispatcher` | `AtMostOnce`, rollback    | The message and the id of its batch |

`of(...)` takes a function creating the message from the data, and `reactive(...)` one creating it reactively, from
the data and the `DispatchContext` of the dispatching transition. A dispatcher with rollback also takes the rollback
message creator. The rollback message creator is part of the transitions of the outbox request, so the dispatcher's
`outbox()` is a copy of the outbox request with it (see `AtMostOnce.withRollback(..)`), with the same name and id.
Requests are triggered on the dispatcher's `outbox()`, which the state machine thereby runs.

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
request on the dispatcher's `outbox()`. A process entity type declared as a constant with `EntityType.of(name, id,
transitions)` takes care of that, as its transitions are created when the state machine first asks for them, after the
outbox requests are built. If one transition triggers on the outbox request the dispatcher was created with, and another
on its `outbox()`, the state machine finds two entity types with the same id when it is created, and fails. Trigger on
the `outbox()`.

## Finding the requests of a process

Every request which is stored is indexed by the id of the entity which dispatched it, `ProcessReferenced`, and a
batched request also by the id of its batch, `BatchReferenced`. A process can thereby find its requests, select the last
one it dispatched to an outbox by `OutboxRequest.dispatchedBy(processId)`, and wait for all the requests of a batch to
complete by a conditional trigger on `OutboxRequest.requestAccepted()`, which is the same event type for
every outbox. A request which is [not stored](#requests-not-stored) isn't indexed, as the index would point to an
entity which doesn't exist.

## Reading what a request sent and received

The outbox request reads its own event log, so that a test checks what it did without knowing which events it stores. A test finds the log of a request of a process, e.g. with `TestApi`'s
`entitiesByIndex(OutboxRequest.ProcessReferenced, processId)` (see [Testing](testing.md)), and asks the request:

| Method                                  | Of            | What it gives                                                                         |
|-----------------------------------------|---------------|---------------------------------------------------------------------------------------|
| `message(log)`                          | Every request | The message, as it was dispatched                                                     |
| `reply(log)`                            | Every request | The last reply stored, as stored: the valid reply of a request accepted or rejected, or the reply itself if it wasn't valid. Empty while none is stored, e.g. in flight, also again after a redispatch, when a transient rejection is followed by a retry, or when the attempts ran out, as the reply leading there isn't stored |
| `attempts(log)`                         | `AtLeastOnce` | The number of the attempt: the first attempt and the retries scheduled, which decide whether another attempt is available. A redispatch on demand doesn't count |
| `redispatchedMessage(log)`              | `AtLeastOnce` | The message sent again by the last redispatch, by a retry or on demand                |
| `redispatchScheduled(log)`              | `AtLeastOnce` | Whether a retry is scheduled                                                          |

When a scheduled retry is due isn't in the event log, but in the delayed trigger of the request, which
`TestApi.delayedTrigger(entityId)` gives, with its `deadline`. The reply is typed `Optional<?>`, as the valid replies
and the replies of a transport are of different types; a transport gives its users a typed one, as
[HTTP](http.md#outboxes) does with `HttpOutbox.response(request, log)`.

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

## Transports

The outbox, `AtLeastOnce` and `AtMostOnce`, is typed on the messages it sends, `M`. It sends them with a
`Transport<M, W>`, which gives a reply of type `W` to a message, or fails. The HTTP transport sends `HttpRequest`s with
an `HttpClient` and gives `HttpResponse`s; [Kafka](kafka.md) sends records and gives the broker's acknowledgement. A
transport implements:

| Method                   | What it does                                                                                       |
|--------------------------|----------------------------------------------------------------------------------------------------|
| `send(message, maxWait)` | Sends the message and gives its reply, or fails                                                    |
| `checked(message)`       | Fails the transition dispatching a message which can't be sent, e.g. with a header the transport adds itself |
| `notSent()`              | The event types of its failures before which the message certainly wasn't sent                    |
| `maybeSent()`            | The event types of its failures after which the message may have been sent                         |
| `failure(throwable)`     | The event type of a failure of `send`, one of the above, `TimeoutExpired`, or null for `SendFailed` |

The outbox handles the failures of every transport alike: it sends a message again after any of them if it sends at
least once, while one sending at most once tells the process by `onNotSent` or `onNoReply`. A refusal which isn't a
failure, e.g. a broker refusing a record as too large, is a reply, which the predicates of the outbox tell apart.

A transport gives its users a builder in its own concepts, as `HttpOutbox.atLeastOnce()` does with status codes, which
builds the outbox with `AtLeastOnceBuilder.of(transport, messageType, replyType, validReplyType)` or
`AtMostOnceBuilder.of(..)` of transport-outbox. The builder is given the data types the messages and replies are stored
with, a `replyParser` making a valid reply of a reply, or telling why it isn't valid, the predicates on the replies,
such as `isAccepted`, and the settings and callbacks named on this page.
