# Databases

The state machine stores its [event logs](data-model.md) in SQL Server (including Azure SQL) or PostgreSQL. The SQL of
each database and the driver it is reached through are in a module of their own, and an application depends on the one
it uses:

| Module                                          | Database              | Driver                       | Connection pool              |
|-------------------------------------------------|-----------------------|------------------------------|------------------------------|
| [database-mssql](../modules/libs/database/mssql)             | SQL Server, Azure SQL | JDBC (Microsoft JDBC Driver) | HikariCP                     |
| [database-pgsql-jdbc](../modules/libs/database/pgsql-jdbc)   | PostgreSQL            | JDBC (PgJDBC)                | HikariCP                     |
| [database-pgsql-r2dbc](../modules/libs/database/pgsql-r2dbc) | PostgreSQL            | R2DBC (r2dbc-postgresql)     | r2dbc-pool                   |
| [database-pgsql-vertx](../modules/libs/database/pgsql-vertx) | PostgreSQL            | Vert.x PostgreSQL client     | The Vert.x client's own pool |

The three PostgreSQL modules run the same SQL. The reactive ones reuse the queries of database-pgsql-jdbc, and create
the schema through its JDBC driver, as [schema creation](schema-creation.md) is done once at startup and does not need
to be reactive. They differ in how the queries reach the database.

## Choosing a database driver

* **SQL Server or Azure SQL:** database-mssql, the only one for them. It is also the only one the
  [hello world demo](hello-world.md) and its Azure deployment are made for.
* **PostgreSQL:** database-pgsql-jdbc, unless there is a reason to avoid blocking drivers. It is the most mature driver, and
  stores a transition in a single round trip.
* **PostgreSQL without blocking:** database-pgsql-vertx, which also stores a transition in a single round trip.
* **database-pgsql-r2dbc** is mainly for comparison. It stores a transition in several round trips, as explained
  below, which makes it the slowest of the PostgreSQL modules when the database is not close by.

## Storing a transition

The changes of a transition, i.e. its new events and triggers, are stored atomically with several SQL statements. How
many round trips to the database this takes depends on the driver:

* **database-mssql** sends the statements in one batch, with an explicit transaction inside it.
* **database-pgsql-jdbc** sends them in one execution. PgJDBC sends each statement separately, but all at once, and
  PostgreSQL runs them in a single implicit transaction, which is rolled back if any of them fails.
* **database-pgsql-r2dbc** runs them one at a time between `BEGIN` and `COMMIT`. R2DBC runs one statement with
  parameters at a time, and r2dbc-postgresql does not send a statement before the one before it has completed, even
  when they are executed at once.
* **database-pgsql-vertx** sends `BEGIN`, the statements and `COMMIT` at once, on one connection. The Vert.x client
  pipelines them, i.e. sends each without waiting for the results of the ones before it. If a statement fails,
  PostgreSQL ignores the ones after it and turns the `COMMIT` into a rollback.

The round trips were measured with a ChangeState-like change of three inserts and a delete, through a proxy delaying
each direction by 10 ms, on a single connection:

| Module               | Median time | Round trips |
|----------------------|-------------|-------------|
| database-pgsql-jdbc  | 27 ms       | 1           |
| database-pgsql-vertx | 25 ms       | 1           |
| database-pgsql-r2dbc | 168 ms      | 6           |

This shows the effect of the round trips only, and is not a measure of throughput under load. With the database on
the same host the difference is small, but it grows with the latency to the database.

## Threads

* **database-mssql and database-pgsql-jdbc** run each query on a virtual thread of its own, as the JDBC drivers block. A
  query holds a pooled connection while it runs.
* **database-pgsql-r2dbc** runs the queries on the event loop threads of Reactor Netty, which the state machine's HTTP
  clients and servers also use. The state machine's processing of the results continues on those threads.
* **database-pgsql-vertx** runs the queries on the event loop threads of a Vert.x instance of its own, next to those of
  Reactor Netty. The state machine's processing of the results continues on them.

## Pros and cons

### database-mssql

Pros:

* The only module for SQL Server and Azure SQL, and the one the demo and its deployment use.
* A transition is stored in a single round trip.
* Its queries name the indexes to use with hints, rather than leaving the choice to the query optimiser.
* The connection pool of `buildPooled()` retries the first connection for 90 seconds, so a service waits for a
  database that is still starting, and `buildWaking` builds one that doesn't wait (see
  [starting without waiting for the database](#starting-without-waiting-for-the-database)).

Cons:

* The driver blocks, so each query takes a virtual thread while it runs.
* UUIDs are stored as `BINARY(16)` rather than `UNIQUEIDENTIFIER`, so they show as binaries in SQL Server's tools
  (see [identifiers](identifiers.md#storing-entity-ids)).
* Connections are configured for Azure: encryption is always on, and the server certificate is validated against
  `*.database.windows.net` unless it is trusted blindly (see [hello world demo](hello-world.md)).

### database-pgsql-jdbc

Pros:

* A transition is stored in a single round trip.
* PgJDBC is the most widely used and mature PostgreSQL driver.
* The connection pool retries the first connection for 90 seconds, as for SQL Server.

Cons:

* The driver blocks, so each query takes a virtual thread while it runs.
* PostgreSQL has no index hints, so the choice of indexes is left to the planner and its statistics.

### database-pgsql-r2dbc

Pros:

* Non-blocking, on the event loops of Reactor Netty, which the HTTP inbox and outbox use already.
* R2DBC is a standard API built on Reactive Streams, which fits the state machine's Reactor pipeline.
* Few dependencies of its own: the R2DBC SPI, the driver, its pool, the SCRAM authentication, and Reactor Netty if
  the application has no HTTP inbox or outbox.

Cons:

* A transition takes a round trip for each statement, plus `BEGIN` and `COMMIT`, as R2DBC runs one statement with
  parameters at a time and the driver does not pipeline them.
* The driver is built against older versions of Reactor and Netty, so the build pins `reactor-netty-core` and
  `reactor-pool` to the versions of the Reactor BOM the state machine uses.
* There is no retry of the first connection at startup.
* SQL of several statements is split at semicolons at the end of a line, which the statements must follow.
* The schema is still created through JDBC, so the JDBC driver is needed too.

### database-pgsql-vertx

Pros:

* Non-blocking, and a transition is stored in a single round trip, as the statements are pipelined.

Cons:

* A Vert.x instance with event loop threads of its own runs next to Reactor Netty, and its futures are converted to
  Reactor.
* More dependencies: Vert.x core and its SQL client, and Jackson 2 next to the state machine's Jackson 3. The build pins
  one version of Netty, the latest, and the SCRAM authentication to the version of Vert.x.
* Statements are only pipelined when prepared statements are cached, which the module turns on. Each connection keeps
  the statements it has prepared.
* A connection is held for the whole of a transition's changes.
* The client leaves the types of parameters to PostgreSQL, which infers each from where it is first used. A parameter
  used where its type is ambiguous must be cast, as the time in the query of the next delayed trigger is.
* There is no retry of the first connection at startup.
* SQL of several statements is split at semicolons at the end of a line, as for R2DBC, and the schema is created
  through JDBC.

## Using a module

With a JDBC module, the state machine is given a data source, built from the module's `Database`. The state machine
finds the database behind it among the modules on the module path or class path:

```java
DataSource dataSource = new DataSourceBuilder(new PgsqlDatabase(), config).buildPooled();
DataSource schemaDataSource = new DataSourceBuilder(new PgsqlDatabase(), adminConfig).build();
new StateMachine(delayer, entityTypes, dataSource, schemaDataSource, schemaName, role, clock, listener);
```

With a reactive module, the state machine is given the module's `Database` and a client of it, which has a connection
pool of its own. The schema data source is a JDBC one, from the same `Database`:

```java
Database database = new PgsqlVertxDatabase();
new StateMachine(
    delayer,
    entityTypes,
    database,
    database.client(config),
    database.dataSource(adminConfig),
    schemaName,
    role,
    clock,
    listener
);
```

The state machine closes the data source or client, and with it the connection pool, when it is closed, or if it
can't be built, e.g. as the schema creation times out. Don't share it with anything that outlives the state machine.

## A state machine without a database

An application which stores nothing needs no database, nor a database module: e.g. a blog serving its articles from
elsewhere, whose page views are [requests not stored](inbox.md#requests-not-stored) and whose articles are
[entities of the session only](entities.md#events-and-entities-not-stored). Its state machine is built without a data
source, client or schema name:

```java
StateMachine stateMachine = StateMachine.builder(entityTypes).listener(listener).build();
```

It has no storage, connects to nothing when it starts, and runs no workers, as there are no delayed or conditional
triggers to fire. Building it refuses the entity types it runs which could store anything, all at once, each named:

* a transition which may store an event, i.e. one of a stored event type on an entity type which is stored;
* a delayed or a conditional trigger, which waits in the database;
* a trigger on an id or index entity type, e.g. the `MessageIds` of an inbox request with `deduplicateOn`, or the
  `RequestIndex` of one which is stored.

An entity which isn't in the session, e.g. one read by its entity id, is not found, and the read fails as one of an
unknown entity does. A transaction with changes to store, which the refusals above should make impossible, fails rather
than drop them. `createSchema` is refused, as there is no schema.

## Starting without waiting for the database

`buildPooled()` returns the pool once it has connected, retrying the first connection for up to 90 seconds, and the
`StateMachine` constructors and builders that take a data source without the database connect to find out which
database it is (see `Database.of`). An application whose database pauses after a period without connections, such as
a serverless Azure SQL database, which takes about a minute to resume, therefore doesn't listen until the database
has resumed. On a host that scales the application to zero, such as Azure Functions Flex Consumption, the first
request after a quiet hour then waits for the whole wake-up with nothing to show for it.

`buildWaking(expected, clock)` builds a pool which doesn't connect when it is built, with a `DatabaseWakeup`, which
connects until the database answers, on a thread of its own, as connecting is what resumes it:

```java
DatabaseWakeup wakeup = new DataSourceBuilder(database, config).buildWaking(Duration.ofSeconds(60), Clock.systemUTC());
StateMachine stateMachine = StateMachine.builder(entityTypes, database, database.client(wakeup.dataSource()), schemaName)
    .build();
// Listen at once, or after waiting a little for the database, which an ordinary cold start finds up
wakeup.await(Duration.ofSeconds(3));
```

* The builder names the database, so building the state machine doesn't connect. It is given no schema data source,
  as creating the schema connects too: the schema is created by
  [the migrate admin process](schema-creation.md#the-migrate-admin-process).
* `isAwake()` tells whether the database has answered, `await(timeout)` waits for it, and `remaining()` how much longer
  it is expected to take, counted down from `expected`, e.g. for a page that says so. The HTTP inbox can answer a
  browser with such a page while the database wakes up (see
  [answering while the database wakes up](http.md#answering-while-the-database-wakes-up)).
* Until the database has answered, a connection asked of `dataSource()` waits for it 2 seconds at most and then fails,
  so that the workers of the state machine don't sit waiting Hikari's 30 seconds for one, and hold up closing the
  state machine while the database is asleep. Once it has answered, connections are taken from the pool as usual. The
  pool keeps Hikari's timeouts, so a connection it opens has as long to log in as one of `buildPooled()`.
* The wake-up tries again a second after each failure, whatever the error, and logs the first one, so a database that
  never answers, e.g. as the login is refused, is waited for until the application stops.
* The state machine closes the pool when it is closed, which stops the wake-up as well. Until the database has
  answered, the pool is shut down in the background, as Hikari waits for a connection being opened for up to the
  login timeout, so closing the state machine isn't held up. `close()` on the wake-up stops
  its thread without closing the pool, which goes on opening connections by itself: `isAwake()` then tells whether the
  pool has one, so a wake-up page stops being shown once the database has answered.

## Testing

The tests run on SQL Server by default. To run them on PostgreSQL, run the build with
`-pl '!:hello-world-api,!:hello-world-backoffice,!:hello-world-mcp,!:doc-diagrams'` and `-Ddatabase=pgsql-jdbc`,
`-Ddatabase=pgsql-r2dbc` or `-Ddatabase=pgsql-vertx`. The tests of the core module that need a database are run by the
core-database-tests module, on the database `-Ddatabase` names, like the tests of the other modules. See the
[contributing guide](https://github.com/the-backend-project/backend/blob/main/CONTRIBUTING.md#building).
