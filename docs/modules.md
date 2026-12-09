# Modules

| Module                                                                | Contains                                                                                       |
|-----------------------------------------------------------------------|------------------------------------------------------------------------------------------------|
| core                                                                  | The state machine, the builder of transition models, and the interface of the databases        |
| [http](http-outbox.md#dispatching-a-request)                          | HTTP messages, HTTP clients and their data types, shared by http-inbox and http-outbox         |
| [database-mssql, database-pgsql-*](databases.md)                      | The SQL of a database and the driver it is reached through, one module per database and driver |
| [http-inbox](http-inbox.md)                                           | Inboxes: entity types receiving HTTP requests and routing them to the entities of an application |
| [http-outbox](http-outbox.md)                                         | Outboxes: entity types sending HTTP requests at least once or at most once                     |
| [backoffice](backoffice.md)                                           | A web application for users signed in with OpenID Connect to look into the entities of an application |
| [test-api](testing.md)                                                | An API for tests to look into and manipulate the database of a state machine                   |
| [diagram](diagrams.md)                                                | State diagrams of entity types, ER diagrams of bounded contexts, sequence diagrams of logs     |
| [templates](cardpayments.md)                                          | Ready-made entity types of a domain, such as card payments                                     |

An application depends on core, the database module of its database, and http-inbox and http-outbox if it receives or
sends HTTP requests. Core knows nothing of HTTP: the HTTP messages and clients are in http, which http-inbox and
http-outbox depend on and pass on to the application. The [backoffice](backoffice.md) of an application is an
application of its own, which depends on the application and on backoffice. See the [apps](apps.md) for complete
applications.

Core exports only what applications use: the packages `com.github.thxmasj.backend.core` (the state machine and the
building of entity types) and `core.database` (the databases, their clients and `DataSourceBuilder`). The http module
exports `com.github.thxmasj.backend.http`: the HTTP messages (`HttpRequest`, `HttpResponse`, `Headers`), the HTTP clients
(`HttpClient`, `NettyHttpClient`, `AccessTokenSupplier`) and the data types of HTTP messages (`HttpDataType`). The
packages under `core.internal`, such as the queries and updates of the databases and the steps of a transition, are
exported only to the other modules of the library, as is `http.internal` to http-inbox and http-outbox. A database
module exports only its `Database`, and provides the queries and updates of its schema to the state machine as a service
from an internal package. It also maps the tables of its schema to their `TableType`, such as the table of the events of
id entities. Its constraint violations give the type of their table, so core tells which entity a conflict is on without
knowing the tables. The internal package of database-pgsql-jdbc is exported to the other PostgreSQL modules, which
share it. To create a schema or look into a database without a state machine, use `Database.createSchema` and the [test
API](testing.md). Why the internals stay behind the exports, and how the build checks it, is in
[Layers and abstractions](principles.md#layers-and-abstractions).

## The graph of the modules

The graph below is drawn from the `module-info.java` of each module when the documentation is built, so it shows the
modules as they are. A box is a module, with the packages it exports, in italics those it exports only to other modules
of the library, and the services it uses or provides: core uses `Database` and `StorageProvider`, and a database module
provides them, which is how the state machine finds its database. An arrow is a `requires`, bold if it is `requires
transitive`, which gives the modules requiring this one the module it requires as well. The modules the library requires
from elsewhere, such as Reactor, are left out, as are the apps.

<object data="../images/com.github.thxmasj.backend.modules.svg" type="image/svg+xml"></object>

[Open the graph of the modules in full size](images/com.github.thxmasj.backend.modules.svg)

The graph shows which module may use which, at compile time. How the layers serve each other at runtime, where core
calls the database modules and the outboxes through its interfaces, is shown in [Layers and
abstractions](principles.md#layers-and-abstractions).

## Java version

The libraries require Java 25, the latest long-term support (LTS) release, and are compiled for it. They use no
language features or APIs of later releases, so applications can stay on an LTS release, with its years of updates,
and can be compiled to native executables with [GraalVM](https://www.graalvm.org/), whose newest release is for
Java 25. The [apps](apps.md) are built that way.

The libraries are committed to stability. They move to a newer release of Java only when it is the next LTS release
and GraalVM supports it, never for a feature of a release in between. An application built on the libraries is not
forced onto a newer Java than it can run on.
