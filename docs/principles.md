# Design principles

The library lets you write an application quickly and keep it running for years with little maintenance. You declare
the domain model, and the library does the plumbing: persistence, transactions, retries, integrations and monitoring.
The principles below explain the choices you meet in the rest of the documentation, and contributions are expected to
follow them.

## Domain-driven design

The model is written in the language of the domain, and nothing else goes into it:

* An entity has an identity and a lifecycle, which is the states of its [entity type](entities.md) and the
  transitions between them.
* An entity corresponds to an aggregate: its event log is its consistency boundary, and its event number guards it
  against concurrent changes. Unlike the usual rule of changing one aggregate per transaction, everything an event
  leads to, across all the entities involved, is stored in one transaction (see [All or nothing](#all-or-nothing)),
  with each entity still guarded by its event number. The library's own machinery, such as inbox and outbox requests
  and id and index entities, is modelled as entities too, which are not aggregates of the domain.
* A state machine, with its entity types and its schema, is a bounded context: one model, in one language. It meets
  other bounded contexts only through its [inboxes](http-inbox.md) and [outboxes](http-outbox.md). The
  [backoffice](backoffice.md) of an application is a bounded context of its own, in a schema of its own.
* An event records something that has happened in the domain, and is named the way the domain experts would say it,
  in the past tense, such as `Merchant suspended` (see [Naming event types](entities.md#naming-event-types)).
* Persistence, messaging and HTTP are not part of the model. The library stores the events, and sends and receives
  requests through [outboxes](http-outbox.md) and [inboxes](http-inbox.md) that are entity types of their own.
* The [state diagrams](diagrams.md#state-diagrams-of-entity-types) and the
  [entity relationship diagrams](diagrams.md#entity-relationship-diagrams-of-bounded-contexts) are generated from the
  model, so developers and domain experts look at the same picture, and it is never out of date.

## Layers speak their own language

Each layer talks to the others in its own concepts, and doesn't leak the concepts of the layer below through its
abstraction. The state machine speaks of entity types, entities and events, and the storage layer translates tables,
keys and database errors into those. An application speaks of HTTP requests and responses at its
[inboxes](http-inbox.md) and [outboxes](http-outbox.md), and the HTTP clients behind them stay in the
[http module](modules.md).

Java packages and modules encapsulate the abstractions: what a module or package exports is its abstraction, and what
lies behind it, such as the queries and updates of a schema, a JDBC client or a driver, stays in non-exported or
`internal` packages (see [Modules](modules.md)). The exports name their own layer's concepts on purpose: the database
interface of core speaks of databases, their clients and SQL, and the http module of HTTP messages and clients, so an
exported `DatabaseClient.sql(...)` or `HttpClient` is no leak. A leak is the other way round, the layer above speaking
of the layer below: the state machine doesn't speak of tables, keys, SQL or JDBC. Between modules the module system
enforces this, because a module only reaches the packages another one exports. Within a module it doesn't, so the
compiled classes are checked with [ArchUnit](https://www.archunit.org/) tests where rules are worth checking, such
as in core that the state machine doesn't depend on the JDBC implementation of the storage. Names leaking as plain
strings, such as a table name in an exception, are no dependency between classes, so neither the module system nor
ArchUnit catches them; they rely on this rule and on review.

## The event log is the source of truth

The [event log](data-model.md) is immutable: events are appended to it and never changed. The current state of an
entity is derived from its events.

## All or nothing

Everything an event leads to, across all the entities involved, is stored in one database transaction or not at all
(see the [architecture](architecture.md)). If another instance changed one of the entities in the meantime, the
transaction fails on the event number and the event is [processed again](entities.md#processing-an-event) from the new
state. No change is ever silently overwritten.

Anything that can't be part of the transaction, such as an HTTP request to another system, is stored in the
transaction and done after it commits. Its outcome comes back as a new event, in a transaction of its own but in
the same [session](sessions.md). That is why
[outboxes](http-outbox.md) can promise at-least-once or at-most-once delivery, and why
[inboxes](http-inbox.md) can deduplicate retried requests.

## No state in memory

Nothing is kept in memory between requests. Any instance can serve any request, instances can be started and stopped
at any time, and a crash loses nothing that was committed (see [Scaling](scaling.md)). There are no caches to warm up
and no local state to keep consistent.

## Correctness never depends on timing

Timing may affect how fast an application is, but never whether it is correct. What it does is decided by its events
and the states they lead to, not by how fast something happens, nor by the order in which concurrent work happens to
run:

* A transition may be calculated again, e.g. after another instance changed one of its entities (see
  [All or nothing](#all-or-nothing)), so it gives the same outcome whenever it is calculated. An effect which must
  happen only once, such as redeeming an authorization code, is not done in the transition, but by an at-most-once
  [outbox](http-outbox.md) request, which is sent once the transaction has committed.
* No cache decides an outcome. A cache may save work, but the outcome is the same without it, and a request answered
  from a cache is answered as it would be without it.
* What must be ready before it is used, such as the endpoints of an OpenID Connect provider, is made ready before,
  e.g. at startup, rather than relied on to be ready in time.
* Where the model does depend on time, e.g. an outbox request given up after its timeout or a
  [delayed trigger](transition-models.md#steps), the time is declared in the model, and its outcome is an event like any
  other.

## Safe to change

An application can be refactored without breaking what is already stored:

* Entity types and event types are identified in the database by UUIDs that are fixed in the code, not by their names
  or by Java class names. You can rename and restructure freely, and the old events can still be read. Once a UUID has
  been used in production, it must never change.
* Schema creation checks an existing schema against the table definitions of the running code (see
  [Schema creation](schema-creation.md)). If they differ, it fails instead of carrying on with a schema the code
  doesn't match.

## Declarative transitions

Transitions are declared in Java with `TransitionModelBuilder`: the event they are taken on, the state they lead to,
the data they assemble and the events they trigger (see [Transition models](transition-models.md)). The library reads
the declarations rather than running them as opaque procedures, so a model can be:

* reviewed as a whole, state by state,
* drawn as [state diagrams](diagrams.md#state-diagrams-of-entity-types), and
* tested through its behaviour, with the [test API](testing.md) instead of the tables.

## Observability built into the model

The severity of an event is an attribute of the transition that accepts it, declared in the model next to the state it
leads to, and `Info` unless said otherwise (see [Monitoring](monitoring.md#severity)). A refused token request is a
`Warning`, and an outbox request that is given up is an `Error`, because the model says so, not because someone
remembered to add a log statement. The events are written for the
platform the application runs on to collect and raise alerts on, so the alerts follow the same model as the
application.
