# Hello world demo

The hello world demo, `modules/apps/hello-world`, is a web application built with the HTTP inbox and the state machine. It
aims at following the principles of [the twelve-factor app](https://12factor.net/), is compiled with GraalVM to a native
executable which boots in a few tens of milliseconds, and is packaged in a container image built from `scratch`.

It has the [modules of an app](apps.md#modules-of-an-app): `domain` holds the greeting, `api` the request creating it, the
page it is answered with and the main class, `backoffice` the backoffice, and `mcp` the MCP server.

## Model

| Entity | Description |
|---|---|
| `Greeting` | A greeting, created for every `GET /`. Its transition to `Greeted` responds with a page saying hello, showing the greeting's entity id. |

The request itself is an entity of the [HTTP inbox](inbox.md), of the inbox request `GreetingRequest` of the API:
the transition of the greeting triggers the response event `GreetingResponseCreated` with the greeting's id on the
request, whichever it is, and the request makes the page of it, which the HTTP server sends to the client.

The inbox also serves its OpenAPI description, with the inbox request `OpenApiRequest` and the entity type `OpenApi`
of the HTTP inbox, neither of which is stored.

The [state diagram](diagrams.md#state-diagrams-of-entity-types) is generated from the model. Hover over the name of an event for its details.

`Greeting`:

<object data="../images/com.github.thxmasj.backend.helloworld.Greeting.svg" type="image/svg+xml"></object>

[Open the diagram in full size](images/com.github.thxmasj.backend.helloworld.Greeting.svg)

The entity types, with those of the HTTP inbox, and how they relate through triggers:

<object data="../images/com.github.thxmasj.backend.helloworld.er.svg" type="image/svg+xml"></object>

[Open the diagram in full size](images/com.github.thxmasj.backend.helloworld.er.svg)

## Endpoints

| Endpoint | Description |
|---|---|
| `GET /` | Creates a greeting and responds with a page saying hello. |
| `GET /openapi.json` | Responds with the [OpenAPI description](http.md#serving-an-openapi-description) of the endpoints that create greetings. It is not stored, so it does not involve the database. |
| `GET /health` | Responds `200 OK` as long as the process is able to serve HTTP. It is not stored, so it does not involve the database, and it is in neither the OpenAPI description nor the tools of the MCP server. |

## Running

Requires Docker (or Podman) with Compose. From the `modules/apps/hello-world` directory:

```shell
docker compose up --build
```

and visit [http://localhost:8080/](http://localhost:8080/). Compose starts a SQL Server database, provisions a
database and login for the demo, runs the schema migration as a one-off process, and then starts the application.

The image can also be built alone, from the repository root:

```shell
docker build -f modules/apps/hello-world/api/Dockerfile -t hello-world-api .
```

### Backoffice

The [backoffice](backoffice.md) of the demo, `modules/apps/hello-world/backoffice`, is an application of its own, in which the
greetings and the requests creating them are looked up. It is the smallest example of the backoffice of an
application: a main method of one line. Compose runs it with the profile `backoffice`, at
http://localhost:8081/backoffice/, with a login and role of its own, signing users in with an OpenID Connect provider
of your own, e.g. Microsoft Entra ID, with the redirect URI `http://localhost:8081/backoffice/callback`:

```shell
export BACKOFFICE_ISSUER=... BACKOFFICE_CLIENT_ID=... BACKOFFICE_CLIENT_SECRET=...
export BACKOFFICE_CLAIM=roles BACKOFFICE_CLAIM_VALUES=backoffice
docker compose --profile backoffice up --build
```

Native compilation takes a few minutes. A change to the documentation or the tests doesn't build the image again:
`.dockerignore` leaves out everything but the poms and the main sources of the libraries and apps, and the tests aren't
compiled. A change to a pom or to the main sources of any library or app does, also of one the image isn't built from,
such as the other app. For a quicker build of a less optimized image, as in the checks of pull requests, pass options
to `native-image` through a build argument:

```shell
docker build -f modules/apps/hello-world/api/Dockerfile -t hello-world-api --build-arg NATIVE_IMAGE_OPTS=-Ob .
```

To run the demo in Azure, see
[deploy-azure](https://github.com/the-backend-project/deploy-azure#deploying-the-hello-world-demo), which deploys it as
[Deploying the applications](deployment.md) describes, from the image a release publishes (see
[The images of a release](deployment.md#the-images-of-a-release)) or one built locally.

The API without native compilation is an ordinary Maven module, `hello-world-api`. `HelloWorldTest` runs it against the test database
the build uses (see `bin/start-mssql.sh`).

### MCP server

The [MCP server](mcp.md) of the demo, `modules/apps/hello-world/mcp`, is an application of its own, which serves the
request of the API as the tool `GreetingRequest` to agents, and sends their calls to the API. It is the smallest example
of the MCP server of an application: a main method of one line. Compose runs it with the profile `mcp`, at
http://localhost:8082/mcp, calling the API at `http://api:8080`. It isn't a protected resource, as the demo's request
needs no access token, so it stores nothing, and has no database login and no migrate admin process:

```shell
docker compose --profile mcp up --build
```

The demo's request needs no access token, so any MCP client can call the tool, e.g. with `curl`:

```shell
curl -s -H 'Content-Type: application/json' \
  -d '{"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {"name": "GreetingRequest", "arguments": {}}}' \
  http://localhost:8082/mcp
```

### Reachability metadata

Native compilation depends on metadata about reflection and resources that static analysis cannot find. The demo
needs none of its own. The libraries ship metadata for what they use in
`META-INF/native-image/com.github.thxmasj.backend/<artifact>/`, and Netty and Reactor ship their own. The core
library's covers HikariCP, the SQL Server driver, and Jackson's handling of records. The HTTP inbox's makes Netty
initialize one class at run time (see [Gaps](#gaps)).

To check the metadata after changing the libraries, add `--exact-reachability-metadata
-H:MissingRegistrationReportingMode=Warn` to the `native-image` command in the `Dockerfile`, run the demo, and look for
`MissingReflectionRegistrationError` and `MissingResourceRegistrationError` in its output. Probes for optional
service providers, such as SLF4J providers, and for native transports of other architectures are expected.

### Configuration

The demo is configured by environment variables:

| Variable | Default | Description |
|---|---|---|
| `PORT` | `8080` | Port to serve HTTP on |
| `DATABASE_HOST` | | SQL Server host |
| `DATABASE_PORT` | `1433` | SQL Server port |
| `DATABASE_NAME` | | Database name |
| `DATABASE_AUTHENTICATION` | `SqlPassword` | How to log in, see below |
| `DATABASE_USER` | | Login, or as below |
| `DATABASE_PASSWORD` | | Password of the login, or as below |
| `DATABASE_ACCESS_TOKEN` | | Access token, with `ActiveDirectoryAccessToken` only |
| `DATABASE_TRUST_SERVER_CERTIFICATE` | `false` | Whether to skip validation of the server certificate. For local use only. |
| `DATABASE_POOL_SIZE` | `10` | Maximum number of database connections |
| `DATABASE_QUERY_TIMEOUT_SECONDS` | `10` | Query timeout |
| `DATABASE_SCHEMA` | `hello_world` | Schema holding the state machine's tables |
| `DATABASE_ROLE` | | Role to grant access to the schema. Required by `migrate` only. |
| `MIGRATE_TIMEOUT_SECONDS` | `180` | How long `migrate` may take, waiting for the database included (see [Waiting for the database](schema-creation.md#waiting-for-the-database)) |

`DATABASE_AUTHENTICATION` is one of:

- `SqlPassword`: with the login and password in `DATABASE_USER` and `DATABASE_PASSWORD`.
- `ActiveDirectoryManagedIdentity`: as the managed identity of the Azure host, with Microsoft Entra ID. `DATABASE_USER`
  is the client id of a user-assigned identity, or unset for the system-assigned one, and there is no
  `DATABASE_PASSWORD`. The tokens are fetched from the managed identity endpoint of App Service and Functions, or else
  from the Instance Metadata Service.
- `ActiveDirectoryAccessToken`: with a Microsoft Entra access token for Azure SQL in `DATABASE_ACCESS_TOKEN`, e.g.
  from `az account get-access-token --resource https://database.windows.net/`, and no user and password. The token is
  not renewed, so this is for admin processes like `migrate`.
- `ActiveDirectoryServicePrincipal`: as a Microsoft Entra service principal, with its client id in `DATABASE_USER` and
  its client secret in `DATABASE_PASSWORD`. The driver gets the tokens with `com.azure:azure-identity`, which is not
  in the native image, so this works on the JVM only, with it and `com.azure:azure-core-http-jdk-httpclient` on the
  class path at the versions managed by the parent POM.

The modes with Microsoft Entra ID are for Azure SQL only.

## The twelve factors

| Factor | How the demo follows it |
|---|---|
| I. Codebase | The demo lives in the same repository as the libraries, and the same image is deployed everywhere. |
| II. Dependencies | Dependencies are declared in the poms of the modules of `modules/apps/hello-world`, each process with only those it needs, and verified against pinned checksums. Maven and the GraalVM builder image are pinned by checksum and digest. The executable is statically linked except for glibc, which is copied into the image, so the image contains nothing it does not declare. |
| III. Config | All configuration is read from environment variables, see [Configuration](#configuration). Credentials and the location of the database have no defaults. |
| IV. Backing services | The database is an attached resource, located by `DATABASE_HOST`, `DATABASE_PORT` and `DATABASE_NAME`. |
| V. Build, release, run | The `Dockerfile` is the build stage. An image combined with an environment is a release, which is run without modification. |
| VI. Processes | The process is stateless. Every request is handled by the state machine, which keeps all state in the database, so any process can handle any request. |
| VII. Port binding | The process serves HTTP by itself, with reactor-netty, on `$PORT`. |
| VIII. Concurrency | Scale out by running more processes against the same database. |
| IX. Disposability | The native executable is listening after a few tens of milliseconds. On `SIGTERM` it stops accepting requests and lets those in flight complete, then stops the state machine's workers once their ongoing work completes, and closes the database connection pool. |
| X. Dev/prod parity | Locally, Compose runs the same image against the same kind of database as other environments. |
| XI. Logs | The events of the state machine are written unbuffered to stdout, as a line of JSON each, for the execution environment to collect and raise alerts on (see [monitoring](monitoring.md)). |
| XII. Admin processes | The schema is created by `hello-world-api migrate`, run as a one-off process from the same image with the same configuration, but with credentials allowed to create the schema. It reads only the settings of the database, and waits for a database that is not available yet (see [The migrate admin process](schema-creation.md#the-migrate-admin-process)). |

## Gaps

Building the demo revealed the following gaps in the libraries and their dependencies, some of which the libraries
work around.

### Native compilation

- **Jackson needs reflection.** The state machine marshals event data with Jackson, which accesses the data classes
  reflectively. Applications must provide reachability metadata for their own data classes. Event references and message
  ids, which the HTTP inbox stores with its events, use data types that need no reflection.
- **Netty puts a direct buffer in the image heap.** Netty 4.2 initializes its classes at build time, but
  `CleartextHttp2ServerUpgradeHandler`, used by the reactor-netty HTTP server, holds a direct buffer, which fails the
  build with GraalVM 25. The HTTP inbox therefore initializes that class at run time. Whether a later Netty version
  makes the setting unnecessary should be checked on each Netty upgrade.
- **Runtime dependencies the server does not use.** reactor-netty brings HTTP/3 with QUIC, and the HTTP modules
  depended on Hibernate Validator, putting them on the runtime classpath of every application. The HTTP modules leave
  out the HTTP/3 and QUIC modules of reactor-netty, which checks for HTTP/3 before using it, and Hibernate Validator is
  optional: an application that checks JSON content against Bean Validation constraints adds it (see
  [inbox requests](inbox.md)). As native compilation analyzes only what is reachable, this shortened it little: the
  demo doesn't parse JSON content, so Hibernate Validator wasn't reachable, and the analysis found about 60 fewer
  reachable types, of some 13,500. The image shrank from 82 to 50 MiB, though, as the native QUIC libraries of every
  platform were embedded in it. reactor-netty's macOS DNS resolver stays, as applications run on macOS during
  development need it to resolve names as the system does, and its native library isn't embedded in the images.
- **No fully static executable on arm64.** Fully static executables require musl, which the GraalVM builder images only
  support on amd64. The demo links glibc dynamically and copies it into the image, which works on both architectures.

### Configuration and backing services

- **Database connections are configured for Azure.** `DataSourceBuilder` always enables encryption and validates the
  server certificate against `*.database.windows.net`. Any other SQL Server must either have such a certificate or be
  trusted blindly with `DATABASE_TRUST_SERVER_CERTIFICATE`. The certificate host name should be configurable, and
  a connection URL, the common way to attach a backing service, is not supported.
- **SQL Server only.** The state machine also supports PostgreSQL, but the demo's configuration and deployment are
  for SQL Server only. The tests run on Microsoft's Azure SQL Database container, in preview, locally and in the
  build.

### Admin processes

- **Schema creation is coupled with the state machine.** The `StateMachine` constructor creates the schema when given a
  schema data source. To create the schema as a separate admin process, the demo calls `CreateSchema` directly.
- **No schema evolution.** A schema that differs from what the code expects is rejected with a checksum mismatch.
  There is no way to migrate an existing schema to a new version.

### Logs

- **Unconditional debug output.** The libraries write debug output to stdout in about 30 places, for example every
  state transition and every change stored, with the requests in full. This output can not be turned off or leveled,
  and is mixed with the application's own log stream and the [events written for monitoring](monitoring.md#the-lines).
  A request to the demo writes about 70 lines, of which 6 are its events, and a platform collecting the lines charges
  for them all.

### HTTP

- **Unroutable requests are bad requests.** The HTTP inbox responds with `400 Bad Request` to requests not matching
  any inbox request, where `404 Not Found` or `405 Method Not Allowed` would be expected for a web page.
- **No readiness check.** Whether the state machine can reach its database is not exposed, so the demo's health check
  only tells whether the process serves HTTP. The demo implements it with an inbox request which is
  [not stored](inbox.md#requests-not-stored), so it does not write to the database.
- **Every request is written to the database.** The HTTP inbox records every request as entities and events, even
  read-only requests like `GET /`, and there is no retention of these records.
