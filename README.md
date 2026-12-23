# The Backend

An event-sourcing library for Java. You model your domain as state machines in plain Java, following domain-driven
design. The library appends the events to an immutable event log, which secrets are masked in or kept out of, takes
the transitions in ACID transactions with optimistic concurrency, deduplicates incoming HTTP requests, and sends
outgoing ones through a transactional outbox.
It is reactive and stateless, runs on the JVM or as a GraalVM native image, and keeps everything in a database,
with no framework. The inbox and outbox are independent of their transport: HTTP, and Kafka, a message broker, in a
repository of its own, which the core doesn't depend on.

## The model is the code, and the diagram is drawn from it

A transition says which event takes an entity from which state to which, and which events it triggers on other
entities. Below on the left are the transitions creating a merchant in the [card payment template](docs/cardpayments.md),
abridged from [MerchantTransitions.java](modules/templates/src/main/java/com/github/thxmasj/backend/templates/cardpayment/MerchantTransitions.java).
On the right is the state diagram the [diagram module](docs/diagrams.md) draws from the same transitions, with no
separate description to keep in sync. Where it is
[published](https://the-backend-project.github.io/backend/images/com.github.thxmasj.backend.templates.cardpayment.MerchantCreation.svg),
it shows the data and triggers of an event when the mouse hovers over its name.

<table>
<tr>
<td>

```java
var transitions = Map.of(
  Begin, List.of(
    onEvent(MerchantCreated)
      .to(Active)
      .trigger(MerchantIdClaimed)
        .on(Ids)
      .when(merchantIdTaken).then(
        onEvent(DuplicateMerchantIdDetected)
          .to(Rejected)
          .trigger(InvalidRequestCompleted)
            .with(d -> "Merchant id ... is taken")
            .on(Request)
      )
      .otherwise(
        onEvent(MerchantActivated)
          .to(Active)
          .trigger(InitialSettlementOpened)
            .on(settlement)
          .trigger(RequestCompleted)
            .on(Request)
      )
  ),
  Active, List.of(...),
  Rejected, List.of()
);
```

</td>
<td>

<img width="444" alt="State diagram of the creation of a merchant: the merchant is activated, or rejected if its id is taken" src="https://the-backend-project.github.io/backend/images/com.github.thxmasj.backend.templates.cardpayment.MerchantCreation.svg">

</td>
</tr>
</table>

## Documentation and apps

Documentation is available at https://the-backend-project.github.io/backend/:

* [Getting started](docs/getting-started.md): add the libraries, declare a model, run it and test it.
* [Design principles](docs/principles.md): what the project optimises for, and why.
* [Architecture](docs/architecture.md): how the parts fit together.

The [apps](docs/apps.md) are applications built with the HTTP inbox and the state machine, compiled to native executables:

* The [hello world demo](modules/apps/hello-world) is a web application following the principles of the twelve-factor app. See
  [Hello world demo](docs/hello-world.md).
* The [identity provider](https://github.com/the-backend-project/identity-provider), in a repository of its own, is an
  OAuth 2.0 authorization server for the client credentials grant, and an OpenID Connect provider for web apps to sign
  users in with. It is a security-critical service that is fully audited, with every registration, token and refusal of
  a client that identified itself in the event log, and whose flows can be read as the diagrams generated from its
  transitions.

Both have a [backoffice](modules/libs/backoffice), an application of its own built with htmx, in which users signed in with OpenID
Connect look up the entities of the application and follow the graph of an entity, with its inbox and outbox requests.
See [Backoffice](docs/backoffice.md).

The hello world demo also has an [MCP server](modules/libs/mcp), an application of its own which serves the requests of
the application's API as tools to agents, and sends their calls to the API with the agent's access token. See
[MCP server](docs/mcp.md).

[deploy-azure](https://github.com/the-backend-project/deploy-azure), a repository of its own, deploys either of them, or any
application built the same way, to Azure Functions with a serverless Azure SQL database. See
[Deploying the applications](docs/deployment.md) for the conventions it relies on.

The [test-api](modules/libs/test-api) module is an API for tests to look into and manipulate the database of a state machine.
See [Testing](docs/testing.md).

## Databases

The state machine stores its event logs in SQL Server (including Azure SQL) or PostgreSQL. The SQL and JDBC driver of
each are in a module of their own, [database-mssql](modules/libs/database/mssql) and [database-pgsql-jdbc](modules/libs/database/pgsql-jdbc), and
an application depends on the one for its database. The `StateMachine` finds it on the module path or class path, by the
database behind the `DataSource` it is given. To build a data source, give `DataSourceBuilder` the module's `Database`,
e.g. `new DataSourceBuilder(new PgsqlDatabase(), config)`. The [hello world demo](modules/apps/hello-world) runs on SQL Server only.

PostgreSQL can also be used without blocking, through the R2DBC driver with [database-pgsql-r2dbc](modules/libs/database/pgsql-r2dbc)
or through the Vert.x client with [database-pgsql-vertx](modules/libs/database/pgsql-vertx). A state machine is then given the
module's `Database` and a `DatabaseClient` from its `client(config)`, which has a connection pool of its own, instead of
a data source. See [Databases](docs/databases.md) for the pros and cons of each module.

An application which stores nothing, all of whose entities are of the session only, runs on a state machine without a
database, from `StateMachine.builder(entityTypes)`, and needs no database module (see
[A state machine without a database](docs/databases.md#a-state-machine-without-a-database)).

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md) for where to start and how the repository is laid out, how to build the project,
run the tests on each database, pin dependency checksums and preview the documentation. Issues can be taken from the
board to a pull request with an agentic workflow, where a coding agent follows the project's conventions in
[AGENTS.md](AGENTS.md).
