# Modules

The library is made of modules, and the modules and their packages are layers. Each layer talks to the others in its own
concepts, and doesn't leak the concepts of the layer below through its abstraction. The core module speaks of entity
types, entities and events, and its storage layer translates tables, keys and database errors into those: when an event
is already stored, it says which entity type the conflict is on, not which table. The layer above never needs to know
how the layer below is built, so either can change without the other. Contributions are expected to follow the rules on
this page.

The graph below is the compile-time view: which module may use which, and the packages each one exports. A module that
implements an interface of another, as the database modules and the outboxes do for core, depends on it, so it is drawn
using it. The services are the one link of the runtime in it: they show how the core module finds its database, as it
uses `Database` and `StorageProvider` and each database module provides them. The modules the library requires from
elsewhere, such as Reactor, are left out, as are the apps.

<object data="../images/com.github.thxmasj.backend.modules.svg" type="image/svg+xml"></object>

[Open the graph of the modules in full size](images/com.github.thxmasj.backend.modules.svg)

What the modules contain, with the pages that describe them:

| Module                                                                | Contains                                                                                       |
|-----------------------------------------------------------------------|------------------------------------------------------------------------------------------------|
| core                                                                  | The state machine, the builder of transition models, and the interface of the databases        |
| [http](http.md#messages)                                              | HTTP messages and their data types, shared by http-inbox and http-outbox                       |
| [database-mssql, database-pgsql-*](databases.md)                      | The SQL of a database and the driver it is reached through, one module per database and driver |
| [http-inbox](http.md#inboxes)                                         | The HTTP inbox: the inbox requests of transport-inbox receiving HTTP requests and answering them with HTTP responses, and the HTTP server receiving them |
| [transport-inbox](inbox.md#transports)                                | Inboxes: entity types receiving messages with any transport, routing, validating, deduplicating and dispatching them to the entities of an application, and replying to them, with an outcome if the transport has no replies to send |
| [transport-outbox](outbox.md#transports)                              | Outboxes: entity types sending messages at least once or at most once with any transport, and their dispatchers |
| [http-outbox](http.md#outboxes)                                       | The HTTP outbox: the outboxes of transport-outbox sending HTTP requests, and the HTTP clients sending them |
| [backoffice](backoffice.md)                                           | A web application for users signed in with OpenID Connect to look into the entities of an application |
| [mcp](mcp.md)                                                         | An MCP server serving the requests of an application's API as tools to agents, and calling the API for them |
| [test-api](testing.md)                                                | An API for tests to look into and manipulate the database of a state machine                   |
| [diagram](diagrams.md)                                                | State diagrams of entity types, ER diagrams of bounded contexts, sequence diagrams of logs     |
| [templates](cardpayments.md)                                          | Ready-made entity types of a domain, such as card payments                                     |

An application depends on core, the database module of its database, and http-inbox and http-outbox if it receives or
sends HTTP requests. Its domain, the entity types, goes in a module of its own, which each of its processes depends
on: the API, which routes its HTTP requests to the domain, and the [backoffice](backoffice.md), an application of its
own, which depends on the API, whose requests it shows too, and on backoffice. The [MCP server](mcp.md) is one too,
which depends on the API, whose requests are its tools, and on mcp. See the [apps](apps.md#modules-of-an-app)
for complete applications built this way.

## Layers

The diagram below is the runtime view, where the layers are packages. Each layer is stacked on the layers it starts or
calls, which may be any layer below it, not only the one beneath it. The core module calls the databases and the
outboxes through interfaces of its own, `Database` and `StorageProvider` for a database and `Action` for an outbox,
which they implement: here they are beneath it, as it calls them, while in the graph above they depend on it. The one
call up is the core module running the transition functions of the application, which it also does through a type of its
own, `TransitionModel`, so it never depends on the application. A box is a package, named in its top left corner, with
the types it serves the layers above. Below them, in italics, are the types of the library's other modules that a layer
passes on in its API, which its module therefore requires transitively. The lower a layer, the darker its shade, and a
dashed border marks an internal package. The package `backend.core` is drawn twice, as the state machine and as the
model, which share it for now.

<div class="layers">
<div class="package l1 w12 open-below"><div class="name">application</div><div class="types">entity types, transition models, data types</div></div>
<div class="package l1 w4 h2 continued"></div>
<div class="package l2 w8"><div class="name">backend.http.inbox</div><div class="types">HttpInbox, HttpServer</div><div class="passes">HttpRequest, HttpResponse, HttpDataType (backend.http), RoutedRequest, Authorization, ReplyEventType (backend.transport.inbox), StateMachine, TransitionModel, EntityType, EventType, DataType (backend.core)</div></div>
<div class="package l3 w8"><div class="name">backend.transport.inbox</div><div class="types">InboxTransitions, InboxRouting, InboxEventTypes, Replies</div><div class="passes">TransitionModel, EntityType, EventType, DataType (backend.core)</div></div>
<div class="package l4 w12"><div class="name">backend.core</div><div class="types">StateMachine, TransitionModelBuilder</div></div>
<div class="package l5 internal w12"><div class="name">backend.core.internal.database</div><div class="types">Storage, ChangeState, EventAlreadyExists</div></div>
<div class="package l6 w12"><div class="name">backend.core.database</div><div class="types">Database, DatabaseClient, TableType</div></div>
<div class="package l7 w12"><div class="name">backend.core</div><div class="types">EntityType, EventType, Event, EventLog, DataType</div></div>
<div class="package l8 w3"><div class="name">backend.database.mssql</div><div class="types">MssqlDatabase, MssqlClient</div><div class="passes">Database, DatabaseClient (backend.core.database)</div></div>
<div class="package l8 w3"><div class="name">backend.database.pgsql.*</div><div class="types">PgsqlDatabase, PgsqlClient, ...</div><div class="passes">Database, DatabaseClient (backend.core.database)</div></div>
<div class="package l8 w6"><div class="name">backend.transport.outbox</div><div class="types">AtLeastOnce, AtMostOnce, Transport</div><div class="passes">TransitionModel, EntityType, EventType, EventLog, DataType (backend.core)</div></div>
<div class="gap w6"></div>
<div class="package l9 w6"><div class="name">backend.http.outbox</div><div class="types">HttpOutbox, HttpClient</div><div class="passes">HttpRequest, HttpResponse (backend.http), AtLeastOnce, AtMostOnce, Transport (backend.transport.outbox)</div></div>
</div>

The application is on top: it builds the state machine and its entity types with the core module, and starts its
inboxes. An inbox receives requests and triggers events on the entities of the application through the core module,
which runs the application's transition functions. The application doesn't call an outbox, but triggers an event on an
outbox request, and once the transaction has committed, the core module runs the `Action` of the outbox that sends it.
The storage and the database interface serve `StateMachine`, and the core module finds the databases that implement them
as services. Core knows nothing of HTTP: the inboxes and the HTTP outboxes use `backend.http`, the package of the HTTP
messages, which their modules pass on to the application. An inbox receives its requests with an `HttpServer`, an
interface of its own module, so that only the implementations, such as `NettyHttpServer`, speak of the library they
serve HTTP with. The inbox requests themselves know nothing of HTTP: `backend.transport.inbox` builds their
transitions and the routing to them, whatever the messages and replies are, and `backend.http.inbox` builds its inbox
requests with it, giving it HTTP requests and responses. The outbox knows nothing of HTTP either: `backend.transport.outbox` sends its messages, whatever they
are, with a `Transport`, an interface of its own, which `backend.http.outbox` implements with an `HttpClient`, so it is
beneath the outbox, as the outbox's action calls it. Again only the implementations of the client, such as
`NettyHttpClient`, speak of the library they send HTTP with. The model is the language
all the layers speak, so it is at the bottom, where each of them can use it, the outboxes and databases too.

Not every layer is on top of the ones beneath it yet. The model and `StateMachine` share the package `backend.core`, so
the packages of core depend on each other in cycles: `StateMachine` uses the storage and the database interface, which
use the model in its package, and the storage also uses the internals of `StateMachine`, which use `StateMachine` in
turn. Giving the model and the internals of `StateMachine` packages of their own breaks these cycles, see
[#439](https://github.com/the-backend-project/backend/issues/439).

## Exports

What a module or package exports is its abstraction, and what lies behind it stays in packages that are not exported, or
are internal and exported only to the other modules of the library. Core exports to everyone only what applications use:
the packages `com.github.thxmasj.backend.core` (`StateMachine` and the building of entity types) and `core.database`
(the databases, their clients and `DataSourceBuilder`). The packages under `core.internal`, such as the queries and
updates of the databases and the steps of a transition, are exported only to the other modules of the library, as is
`http.internal` to http-inbox and http-outbox. A database module exports only its `Database`, and provides the queries
and updates of its schema to the core module as a service from an internal package. It also maps the tables of its
schema to their `TableType`, such as the table of the events of id entities. Its constraint violations give the type of
their table, so core tells which entity a conflict is on without knowing the tables. The internal package of
database-pgsql-jdbc is exported to the other PostgreSQL modules, which share it. To create a schema or look into a
database without a state machine, use `Database.createSchema` and the [test API](testing.md).

Some exported packages are about the layer below by design, and using their concepts is no leak: `core.database` is the
interface of the databases, which speaks of databases, clients and SQL, and `http` speaks of HTTP messages.
A leak is the rest of the core module, or an application, having to speak of tables, SQL or drivers to do its work.

## Classes

The same goes for the classes within a package:

* **Answer in the caller's concepts.** A method returns what its callers need, in the concepts they work in. It
  doesn't return a helper's working types for them to take apart, and a facade doesn't pass such types on. The class
  that walks the event log of an entity keeps its steps to itself, and answers `StateMachine` with the current
  state or the events to reverse.
* **The most restrictive access level.** Every class, method and field is as private as its users allow: private if
  it can be, package-private before public. A package-private class has no public members, and a class that nothing
  extends is `final`.
* **No dependency cycles**, between modules, between packages or between classes. A type that both sides need goes
  where neither has to depend on the other, such as a file of its own rather than a type nested in one of them.

## Checks

Where it can, the build checks these rules:

* Between modules, the module system checks them: a module reaches only the packages another one exports, as the graph
  above shows. New or wider exports in a `module-info.java` are reviewed as changes to an abstraction.
* Within core, [ArchUnit](https://www.archunit.org) tests in `ArchitectureTest` check that the exported `core.database`
  doesn't depend on core's internals, that nothing else in core depends on the JDBC client, which only the database
  modules of the JDBC drivers use, and that the storage layer doesn't depend on `StateMachine` or
  `TransitionModelBuilder`. The cycles between the packages of core, above, are not checked until they are broken.
* Concepts leaking as names or strings, such as the name of a table in an exception, are no dependency between
  classes, and nothing but review catches them. Nor does anything check the cycles between the classes of a package,
  or a helper's types passed through a facade.
