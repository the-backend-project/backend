# Getting started

This page builds a small application step by step: the [hello world demo](hello-world.md), whose complete source is in
`modules/apps/hello-world`. Every `GET /` creates a `Greeting` entity, whose transition responds with a page saying hello. Along
the way it shows what an application consists of and where to read more about each part.

## Requirements

* Java 25 or later (see [Java version](#java-version)) and Maven 3.9 or later.
* A database: SQL Server, Azure SQL or PostgreSQL (see [Databases](databases.md)). For development, the scripts in
  `bin` start one in a container: `bin/start-mssql.sh` on port 11433 or `bin/start-postgres.sh` on port 15432.

### Java version

The libraries require Java 25, the latest long-term support (LTS) release, and are compiled for it. They use no language
features or APIs of later releases, so an application can stay on an LTS release, with its years of updates, and can be
compiled to a native executable with [GraalVM](https://www.graalvm.org/), whose newest release is for Java 25. The
[apps](apps.md) are built that way. The libraries move to a newer release of Java only when it is the next LTS release
and GraalVM supports it, never for a feature of a release in between, so an application is never forced onto a newer
Java than it can run on.

## Adding the libraries

The libraries are published to [GitHub Packages](https://github.com/orgs/the-backend-project/packages?repo_name=backend)
on each [release](https://github.com/the-backend-project/backend/releases). Depend on the module of your database, and
on the HTTP inbox if the application receives HTTP requests. Both bring in the core module:

```xml
<dependency>
  <groupId>com.github.thxmasj.backend</groupId>
  <artifactId>http-inbox</artifactId>
  <version>${backend.version}</version>
</dependency>
<dependency>
  <groupId>com.github.thxmasj.backend</groupId>
  <artifactId>database-mssql</artifactId>
  <version>${backend.version}</version>
</dependency>
```

Set `backend.version` to the version of a release. For PostgreSQL, use `database-pgsql-jdbc` or one of the reactive
modules instead of `database-mssql`. See [Modules](modules.md) for what each module contains.

The libraries are Java modules. An application that is a module itself requires them in its `module-info.java`:

```java
module com.example.helloworld {
  requires com.github.thxmasj.backend.database.mssql;
  requires com.github.thxmasj.backend.http.inbox;
}
```

### Getting the libraries from GitHub Packages

Add the repository to the application's `pom.xml`:

```xml
<repositories>
  <repository>
    <id>github-backend</id>
    <url>https://maven.pkg.github.com/the-backend-project/backend</url>
  </repository>
</repositories>
```

GitHub Packages asks for a token even to read public packages. Create a [personal access token
(classic)](https://github.com/settings/tokens) with the scope `read:packages`, and give it to Maven in
`~/.m2/settings.xml`, in a server with the id of the repository:

```xml
<settings>
  <servers>
    <server>
      <id>github-backend</id>
      <username>your GitHub user name</username>
      <password>the token</password>
    </server>
  </servers>
</settings>
```

The packages are public, so any token with `read:packages` reads them. A build in GitHub Actions can use the token the
workflow gets, `GITHUB_TOKEN`, with `packages: read` in the job's `permissions`. `actions/setup-java` writes the
`settings.xml` when given the id, with the credentials in the environment variables `GITHUB_ACTOR` and `GITHUB_TOKEN`
(`server-username-env-var` and `server-password-env-var` name others, such as a secret's):

```yaml
- uses: actions/setup-java@v6
  with:
    java-version: '25'
    distribution: 'temurin'
    server-id: github-backend
- run: mvn -B verify
  env:
    GITHUB_TOKEN: ${{ secrets.GITHUB_TOKEN }}
```

### Building the libraries from source

To try a change that hasn't been released yet, install the libraries from source into the local Maven repository, and
set `backend.version` to `0-SNAPSHOT`, the version of the poms on `main`:

```shell
git clone https://github.com/the-backend-project/backend.git
cd backend
mvn install -DskipTests -pl :database-mssql,:http-inbox -am
```

## Declaring the model

An [entity type](entities.md) has a name and a UUID, a set of states and the event types that move its entities
between them, and its transitions. The UUIDs are what is stored in the database, so generate them once and never
change them (see the [design principles](principles.md#safe-to-change)):

```java
EntityType Greeting = EntityType.of("Greeting", UUID.fromString("8a4c1d36-4f0e-4b8e-9a47-2f5f0c0b6d11"), Greetings::transitions);

enum States implements State {
  Greeted
}

EventType<Void, Void> GreetingRequested = EventType.of(
    "Greeting requested",
    UUID.fromString("0b7f8f43-37a3-4f26-9a5c-6f3ad6f1c2a4")
);

ResponseEventType<String> GreetingResponseCreated = new ResponseEventType<>(
    "Greeting response created",
    UUID.fromString("d2c9b8f1-6a0e-4a43-8f8e-1c0f6e3b7a52"),
    DataType.string()
);
```

The requests the application receives are entities too, of the [HTTP inbox](inbox.md). An inbox request matches
requests and says which event they trigger on which entity, here `GreetingRequested` on a new `Greeting` for every
`GET /`, and turns the response event into an HTTP response. The inbox requests are the API of the application, kept
apart from its model, which doesn't know which requests reach it:

```java
HttpInboxRequest<Void> GreetingRequest = HttpInboxRequest
    .matching(m -> m.requestLine().matches("GET /(\\?.*)?"))
    .noContent()
    .process(GreetingRequested, Greeting, newEntity())
    .response(
        GreetingResponseCreated,
        c -> new HttpResponse<>(
            200,
            "OK",
            Headers.of("Content-Type", "text/html;charset=UTF-8", "X-Correlation-Id", c.correlationId()),
            page(c.input(), c.correlationId()).getBytes(StandardCharsets.UTF_8)
        )
    )
    .build("GreetingRequest", UUID.fromString("5e3d4a8c-0f2b-4c6e-b1d7-9a8f7e6d5c4b"));
```

<object data="../images/com.github.thxmasj.backend.helloworld.api.GreetingRequest.svg" type="image/svg+xml"></object>

[Open the GreetingRequest diagram in full size](images/com.github.thxmasj.backend.helloworld.api.GreetingRequest.svg)

The [transitions](transition-models.md) say what happens on each event type in each state. A greeting starts in
`Begin`, and `GreetingRequested` takes it to `Greeted`. On the way, the transition triggers the response on the request
that is waiting for it, `HttpInbox.Request`, which stands for whichever inbox request the greeting was requested by.
The entity type is given the method creating its transitions, `Greetings::transitions`, which is called when they are
first asked for. The transitions can thereby refer to the entity type itself and to other entity types declared the same
way (see
[Entities](entities.md)):

```java
private static Map<State, List<TransitionModel<?, ?>>> transitions() {
  return Map.of(
      Begin, List.of(
          onEvent(GreetingRequested).to(States.Greeted)
              .assemble(c -> c.log().entityId().toString())
              .trigger(GreetingResponseCreated).with(id -> id).on(Request).identifiedBy(entityIdFromSession())
              .output()
      ),
      States.Greeted, List.of()
  );
}
```

The diagram of `Greeting`, drawn from these transitions:

<object data="../images/com.github.thxmasj.backend.helloworld.Greeting.svg" type="image/svg+xml"></object>

[Open the Greeting diagram in full size](images/com.github.thxmasj.backend.helloworld.Greeting.svg)

The inbox of the application is created from its inbox requests:

```java
HttpInbox Inbox = HttpInbox.of(List.of(GreetingRequest));
```

Its `entityTypes()` are the inbox's own: the inbox requests and `RequestRouting`, which routes a request to the inbox
request matching it and is not stored. The state machine is given them, and also runs the entity types their
transitions trigger events on, here `Greeting` and `RequestIndex`, which indexes the requests by the entities they were
processed on, and so on, so the entity types of the application are found from the inbox. The inbox also checks that
the inbox request takes the response the greeting gives, `GreetingResponseCreated`, when the state machine asks for the
entity types of the inbox. The demo keeps the model in `Greetings.java`, in its module `domain`, and the inbox request
and the inbox in `Api.java`, in its module `api` with the main class (see [Modules of an app](apps.md#modules-of-an-app)).

## Running it

Build a data source with the database module, give it to a `StateMachine` with the entity types of the inbox, and serve
HTTP with an `HttpServer` of the inbox, here `NettyHttpServer`, which serves it with reactor-netty:

```java
Database database = new MssqlDatabase();
StateMachine stateMachine = new StateMachine(
    null,                         // no delayer
    Api.Inbox.entityTypes(),
    new DataSourceBuilder(database, config.database()).buildPooled(),
    null,                         // the schema is created by a separate admin process
    config.schema(),
    null,
    Clock.systemUTC(),
    new JsonLinesListener()       // writes the events to stdout, one line of JSON each
);
HttpServer.Listening server = new NettyHttpServer(stateMachine, Api.Inbox).listen(config.port());
```

The schema is created before the application starts by its migrate admin process, `hello-world-api migrate`, which
runs `Migration` of the core module with credentials that are allowed to create it (see
[The migrate admin process](schema-creation.md#the-migrate-admin-process)). The state machine can also create the schema itself when it is given a second data source and a
role (see [Schema creation](schema-creation.md)).

To run the demo with its database in containers, see [Running](hello-world.md#running) on its page.

### Without a database

An application which stores nothing, e.g. one serving pages from elsewhere with
[requests not stored](inbox.md#requests-not-stored), needs no database. Build its state machine with
`StateMachine.builder(entityTypes)`, which takes no data source, client or schema name, and no database module:

```java
StateMachine stateMachine = StateMachine.builder(Inbox.entityTypes())
    .listener(new JsonLinesListener())
    .build();
HttpServer.Listening server = new NettyHttpServer(stateMachine, Inbox).listen(port);
```

Every entity is then of the session only, and building the state machine refuses what could store anything (see
[A state machine without a database](databases.md#a-state-machine-without-a-database)). It starts without connecting
to anything, e.g. on every cold start of a function app.

## Testing it

The demo's `HelloWorldTest` runs the application against the test database the way it is deployed: it creates a
schema with a random name, starts the state machine and the server, and sends HTTP requests to it. Most tests of an
application should drive it like this, the way its clients do.

To look into the entities, or to put them in a given state before a scenario, add the `test-api` module in test scope
and use its `TestApi` instead of querying the tables (see [Testing](testing.md)):

```java
var api = new TestApi(dataSource, schema, Api.Inbox.entityTypes(), Clock.systemUTC());
```

## Next steps

* [Architecture](architecture.md): how the state machine, the inboxes, the outboxes and the database work together.
* [Transition models](transition-models.md): assembling data, triggering events on other entities and choosing
  between transitions.
* [Outboxes](outbox.md): sending requests to other systems at least once or at most once.
* [Monitoring](monitoring.md): the severity of events and alerting on them.
* [Card payments](cardpayments.md): a complete, realistic model to learn from.
