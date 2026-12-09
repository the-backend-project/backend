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

## Layers and abstractions

Each layer talks to the others in its own concepts, and doesn't leak the concepts of the layer below through its
abstraction. The state machine speaks of entity types, entities and events. The storage layer under it translates
tables, keys and database errors into those: when an event is already stored, it says which entity type the conflict
is on, not which table. The layer above never needs to know how the layer below is built, so either can change
without the other.

The layers are stacked below, each on the layers it uses. A box is a module, named in its top left corner, and the
layers in core are its packages, in boxes of their own. In a box are the types it serves the layers above. A dashed
border marks a package that is internal, exported only to the other modules of the library.

<div class="layers">
<div class="module w4"><div class="name">application</div><div class="types">entity types, transition models, data types</div></div>
<div class="module w8"><div class="name">backend.http.inbox</div><div class="types">HttpInbox, HttpInboxListener</div><div class="requires">requires backend.http</div></div>
<div class="module w12"><div class="name">backend.core</div>
<div class="package"><div class="name">backend.core</div><div class="types">StateMachine, TransitionModelBuilder</div></div>
<div class="package internal"><div class="name">backend.core.internal.database</div><div class="types">Storage, ChangeState, EventAlreadyExists</div></div>
<div class="package"><div class="name">backend.core.database</div><div class="types">Database, DatabaseClient, TableType</div></div>
<div class="package"><div class="name">backend.core</div><div class="types">EntityType, EventType, Event, EventLog, DataType</div></div>
</div>
<div class="module w3"><div class="name">backend.database.mssql</div><div class="types">MssqlDatabase, MssqlClient</div></div>
<div class="module w3"><div class="name">backend.database.pgsql.*</div><div class="types">PgsqlDatabase, PgsqlClient, ...</div></div>
<div class="module w6"><div class="name">backend.http.outbox</div><div class="types">AtLeastOnce, AtMostOnce</div><div class="requires">requires backend.http</div></div>
</div>

The application and the inboxes are on top of the state machine: they give it events, and an inbox triggers events on
the entities of the application. The outboxes and the databases plug in beneath it, and the state machine calls them
through interfaces of core, which they implement. The application doesn't call an outbox, but triggers an event on an
outbox request, and once the transaction has committed, the state machine runs the `Action` of the outbox that sends it.
The storage and the database interface serve the state machine, and the state machine finds the databases that implement
them as services. The inboxes and the outboxes require `backend.http`, the module of the HTTP messages and clients. The
model is the language all the layers speak, so it is at the bottom of core, where each of them can use it, the outboxes
and databases too.

Not every layer is on top of the ones beneath it yet. The model and the state machine share the package `backend.core`,
so the packages of core depend on each other in cycles: the state machine uses the storage and the database interface,
which use the model in its package, and the storage also uses the internals of the state machine, which use the state
machine in turn. Giving the model and the internals of the state machine packages of their own breaks these cycles,
see [#439](https://github.com/the-backend-project/backend/issues/439).

Modules and packages draw the lines between the layers. What a module or package exports is its abstraction, and what
lies behind it stays in packages that are not exported, or are `internal` and exported only to the other modules of
the library (see [Modules](modules.md)): the queries of a schema, the JDBC client and the drivers. Some exported
packages are about the layer below by design, and using their concepts is no leak: `core.database` is the interface
of the databases, which speaks of databases, clients and SQL, and `http` speaks of HTTP messages and clients. A leak is
the state machine, or an application, having to speak of tables, SQL or drivers to do its work.

The same goes for the classes within a package:

* **Answer in the caller's concepts.** A method returns what its callers need, in the concepts they work in. It
  doesn't return a helper's working types for them to take apart, and a facade doesn't pass such types on. The class
  that walks the event log of an entity keeps its steps to itself, and answers the state machine with the current
  state or the events to reverse.
* **The most restrictive access level.** Every class, method and field is as private as its users allow: private if
  it can be, package-private before public. A package-private class has no public members, and a class that nothing
  extends is `final`.
* **No dependency cycles**, between modules, between packages or between classes. A type that both sides need goes
  where neither has to depend on the other, such as a file of its own rather than a type nested in one of them.

Where it can, the build checks these rules:

* Between modules, the module system checks them: a module reaches only the packages another one exports (see the [graph
  of the modules](modules.md#the-graph-of-the-modules)). New or wider exports in a `module-info.java` are reviewed as
  changes to an abstraction.
* Within core, [ArchUnit](https://www.archunit.org) tests in `ArchitectureTest` check that the exported `core.database`
  doesn't depend on core's internals, that nothing else in core depends on the JDBC client, which only the database
  modules of the JDBC drivers use, and that the storage layer doesn't depend on `StateMachine` or
  `TransitionModelBuilder`. The cycles between the packages of core, above, are not checked until they are broken.
* Concepts leaking as names or strings, such as the name of a table in an exception, are no dependency between
  classes, and nothing but review catches them. Nor does anything check the cycles between the classes of a package,
  or a helper's types passed through a facade.
