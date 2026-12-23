# Apps

The apps are complete applications built with the HTTP inbox and the state machine. The
[hello world demo](hello-world.md), in `modules/apps/hello-world`, is a hello world web application following the
principles of the twelve-factor app. It is compiled with GraalVM to a native executable, packaged in a container
image built from `scratch`, and runs on SQL Server with Docker Compose. It has a [backoffice](backoffice.md), an
application of its own in which users signed in with OpenID Connect look into its entities:
`modules/apps/hello-world/backoffice`, and an [MCP server](mcp.md), an application of its own which serves the requests
of its API as tools to agents: `modules/apps/hello-world/mcp`.

The other apps live in repositories of their own, built on the released libraries from
[GitHub Packages](getting-started.md#getting-the-libraries-from-github-packages) with `backend-parent` as their parent
pom. The [identity provider](https://github.com/the-backend-project/identity-provider) is an OAuth 2.0 authorization
server for the client credentials grant, and an OpenID Connect provider for web apps to sign users in with. It is laid
out as the hello world demo is, with a backoffice of its own. [Kibitzer](https://github.com/the-backend-project/kibitzer)
is another: it analyses chess games with Stockfish and has a language model summarise them. It is laid out as described below, with an engine service as a second process besides
the API, which the API sends the games to through the [HTTP outbox](outbox.md).
[ncpeh-demo](https://github.com/the-backend-project/ncpeh-demo) is another, written in Kotlin: a demo of a national
contact point for eHealth, which shares the Patient Summaries of Norwegian patients with health professionals in other
countries of MyHealth@EU, as FHIR documents. Each request is an inbox request whose event log is its audit trail. Its
national services are asked through at-most-once outbox requests, and disclosures are published with the Kafka outbox
to a citizen portal. A library can live in a repository of its own too: [transport-kafka](https://github.com/the-backend-project/transport-kafka) has the [Kafka](kafka.md)
transport.

## Modules of an app

An app is a directory with an aggregator pom, which holds a module for its domain and a module for each of its
processes. Each process is a native image of its own, built from its own module and the modules it depends on. The
image of the API, which serves the public, therefore has no code of the backoffice, and an SBOM or a vulnerability
scan of it doesn't list the backoffice's dependencies. The reverse doesn't hold: the backoffice depends on the API, so
its image also has the code and the dependencies of the API (see below).

```
modules/apps/hello-world/
  pom.xml
  domain/       hello-world-domain: the entity types and their transitions, a library without a main class
  api/          hello-world-api: native image serving the HTTP API, the routes of its requests to the domain
  backoffice/   hello-world-backoffice: native image of the backoffice
  mcp/          hello-world-mcp: native image of the MCP server
```

- **domain** holds the entity types of the app, their transitions and the events they answer requests with, and nothing
  of HTTP but the [inbox](inbox.md) group `Request` and the response event types they answer on, as the
  [card payment template](cardpayments.md) does. It doesn't know which requests reach it, so another API could be built on
  the same domain.
- **api** holds the routes of the HTTP requests (`HttpInboxRequest`s) to the domain, how its responses are made of the
  answers of the domain, the configuration, the main class, its `Dockerfile` and its native-image configuration. The
  admin process that creates the schema is its subcommand `migrate`, which runs `Migration` of the core module (see
  [The migrate admin process](schema-creation.md#the-migrate-admin-process)).
- **backoffice** depends on the API, as the requests are entities too, stored in the schema with the entities of the
  domain, and the backoffice shows both. Its image therefore also has what the API needs, such as the endpoints and
  their dependencies, though the backoffice doesn't run them. The API doesn't depend on the backoffice.
- **mcp** depends on the API, whose inbox requests are its tools, and calls the API over HTTP rather than running them.
  Its image has what the API needs too, as the backoffice's has. The API doesn't depend on the MCP server.

The artifact ids follow the directories, as `hello-world-api`, and so do the names of the images and of the executables
in them. The Java modules can't share a package, so the domain keeps the package of the app, e.g.
`com.github.thxmasj.backend.helloworld`, and each process module has one below it, e.g. `...helloworld.api`. An app
that runs other kinds of process, such as a worker running only the delayed triggers of its state machine, adds a
module for each the same way.

The apps can be [deployed to Azure Functions](deployment.md) with a serverless Azure SQL database by
[deploy-azure](https://github.com/the-backend-project/deploy-azure), a repository of its own, as can any other application built
the same way.

See the [architecture](architecture.md) for the parts the apps are built from.

## Documenting an app

The page of each app has the same sections, in this order, so that the model comes first and what is particular to the
app comes after what all apps have:

1. **Model.** A table of the app's entity types, the state diagram of each and an ER diagram of the whole model. The
   diagrams are generated by the `doc-diagrams` module (see [Diagrams](diagrams.md)), which a new app is added to.
2. **Endpoints.** The HTTP requests the app serves.
3. What is particular to the app, such as the
   [credentials](https://github.com/the-backend-project/identity-provider/blob/main/docs/identity-provider.md#credentials) of the identity provider
   or the [twelve factors](hello-world.md#the-twelve-factors) of the demo.
4. **Running.** How to run it with Docker Compose and build its image, with its **Configuration**.
5. **Gaps.** What the app or the libraries lack.
