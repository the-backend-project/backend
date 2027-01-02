# Deploying the applications

The [apps](apps.md) are deployed to [Azure Functions](https://learn.microsoft.com/azure/azure-functions/), with a
serverless Azure SQL database, and optionally [Event Hubs](#kafka-on-event-hubs) for Kafka, by [deploy-azure](https://github.com/the-backend-project/deploy-azure): a
[Pulumi](https://www.pulumi.com) program, and a library for Pulumi programs, in a repository of its own. It deploys any
other application that follows the same conventions too. Its README describes how to deploy the
[hello world demo](hello-world.md) and the
[identity provider](https://github.com/the-backend-project/identity-provider), what is deployed, how the
application and its migrate admin process log in to the database, and its configuration.

This page describes the conventions: what a deployment relies on an application to do. The hello world demo of this
repository defines them, and deploy-azure relies on them, so a change to one of them changes the interface between the
two repositories. deploy-azure's tests check them against a release of the libraries, the one in `backend.version` of its
pom: they run the hello world demo of that release from its image, as the migrate admin process and from the function
package built from the image, and read the lines of its `JsonLinesListener` with the query of the alerts.

## The image

The application is a container image for `linux/amd64` with an entry point which serves HTTP on the port in `PORT`. It
is built from `scratch` or otherwise holds only what the executable needs, which is linked statically, or dynamically
against a C library in the image, as the native images of the apps are (see
[Native compilation](hello-world.md#native-compilation)).

Flex Consumption doesn't run container images, so the deployment builds a package from the file system of the image
and runs the entry point as a
[custom handler](https://learn.microsoft.com/azure/azure-functions/functions-custom-handlers), to which the Functions
host proxies every request.

### The images of a release

A [release](https://github.com/the-backend-project/backend/releases) publishes the image of each process of the hello
world demo to the GitHub Container Registry, built for `linux/amd64` from the release's version, so that a deployment
takes an image built by CI instead of building one, which takes long on another architecture. The images are public,
and are named after the app and the process, tagged with the release's version:

| Image | Built from |
|---|---|
| `ghcr.io/the-backend-project/hello-world-api:<version>` | `modules/apps/hello-world/api` |
| `ghcr.io/the-backend-project/hello-world-backoffice:<version>` | `modules/apps/hello-world/backoffice` |
| `ghcr.io/the-backend-project/hello-world-mcp:<version>` | `modules/apps/hello-world/mcp` |

The apps in repositories of their own publish their images the same way on their own releases, such as
`ghcr.io/the-backend-project/identity-provider-api` and `ghcr.io/the-backend-project/identity-provider-backoffice` of
the [identity provider](https://github.com/the-backend-project/identity-provider).

A tag can be pushed again, so the summary of the release's run of the workflow
[Publish package to GitHub Packages](https://github.com/the-backend-project/backend/actions/workflows/maven-deploy.yml)
lists the digest of each image too, by which a deployment pins the image it runs, such as
`ghcr.io/the-backend-project/hello-world-api@sha256:...`. The images are built from the same `Dockerfile` as a local
build, without quick build mode, so a published image deploys as one built locally does. deploy-azure pulls the image
for `linux/amd64` if it isn't in the local Docker engine, so a stack's `image` can name a published image directly, as
[Deploying the hello world demo](https://github.com/the-backend-project/deploy-azure#deploying-the-hello-world-demo)
in its README shows.

## The database

The application reads its database configuration from environment variables, as the apps do (see the
[configuration of the demo](hello-world.md#configuration)). The deployment sets these:

| Variable | Set to |
|---|---|
| `DATABASE_HOST` | The host name of the Azure SQL server |
| `DATABASE_NAME` | The name of the database |
| `DATABASE_SCHEMA` | The schema of the state machine's tables, if the deployment is configured with one. Otherwise the application uses its default. |
| `DATABASE_AUTHENTICATION` | `ActiveDirectoryManagedIdentity`: the application logs in as a managed identity, with tokens of Microsoft Entra ID |
| `DATABASE_USER` | The client id of the managed identity to log in as |
| `DATABASE_ROLE` | The role which the migrate admin process grants access to the schema, and which the application's user is member of. Set for the migrate admin process only. |

There are no passwords. The apps also log in with a Microsoft Entra access token in `DATABASE_ACCESS_TOKEN`, when
`DATABASE_AUTHENTICATION` is `ActiveDirectoryAccessToken`, which the deployment doesn't set, but which runs an
application by hand against the deployed database, with a token from `az account get-access-token`.

## The migrate admin process

Running the entry point with the arguments in the deployment's `migrateArgs`, `migrate` by default as in the apps,
creates or verifies the schema, granting access to the role in `DATABASE_ROLE`, and exits (see
[Schema creation](schema-creation.md)). It logs in as a managed identity of its own, with the same variables as the
application, and needs no more rights in the database than creating schemas and tables, as the `migrate` services of
the apps have for local runs. It owns the schemas it creates, which lets it grant access to them.

deploy-azure stops a migrate admin process still running after 200 seconds. The apps' migrate admin process waits for
a database that is not available yet, such as a serverless database resuming from auto-pause on its first connection,
for at most `MIGRATE_TIMEOUT_SECONDS` in all, 180 by default, which stays below that limit (see
[Waiting for the database](schema-creation.md#waiting-for-the-database)).

## The lines for monitoring

The application writes its events to stdout with `JsonLinesListener` of the core module (see
[Monitoring](monitoring.md)), which the Functions host collects in Application Insights. The alerts of the deployment
count the lines of severity `WARNING`, `ERROR` and `CRITICAL`, by `entityType` and `eventType`, and show their
`entityId`, `eventNumber`, `correlationId` and `message`. Those are the fields of the lines the alerts rely on, as
`JsonLinesListener` writes them.

## Kafka on Event Hubs

An application using the [Kafka](kafka.md) transport connects to
[Azure Event Hubs](https://learn.microsoft.com/azure/event-hubs/azure-event-hubs-kafka-overview) when deployed, which
speaks the Kafka protocol, and whose event hubs are the topics. The deployment provisions it as an option, which
deploy-azure's README describes in [Kafka on Event Hubs](https://github.com/the-backend-project/deploy-azure#kafka-on-event-hubs):

- **The namespace.** A stack creates an Event Hubs namespace of the Standard tier, the lowest with the Kafka endpoint,
  with the event hubs it names. Several applications share it, e.g. one which produces records and one which consumes
  them: the stacks of the others connect to the namespace of the one which created it.
- **The connection.** Each application connects with the connection string of an authorization rule of its own on the
  namespace, which may send and listen. It doesn't log in with a managed identity, as it does to the database: the
  Kafka trigger of the Functions host can't use one, and the application's own Kafka clients can't yet
  ([transport-kafka#7](https://github.com/the-backend-project/transport-kafka/issues/7)).
- **The settings.** The deployment sets the Kafka endpoint, the `bootstrap.servers` of the application's Kafka clients,
  and their `sasl.jaas.config`, which holds the connection string and is a secret, in the environment variables named
  in its configuration. Which variables an application reads its Kafka settings from is the application's own, as for
  the [other settings](#other-settings), and not a convention. The constant ones, `security.protocol` `SASL_SSL` and
  `sasl.mechanism` `PLAIN`, are set as plain values.
- **The Kafka triggers.** An application scales to zero, and a consumer polling Kafka stops with it, so the Functions
  host consumes the records instead, with the Kafka triggers of functions which the deployment generates, and sends them
  to the application. The application gives the names of those functions to `KafkaTriggerFilter`, which
  [transport-kafka#30](https://github.com/the-backend-project/transport-kafka/issues/30) replaces (see
  [Records delivered by the Functions host](kafka.md#records-delivered-by-the-functions-host)).

## Other settings

Other environment variables of an application are set in the deployment's configuration, as plain values, as secrets,
or as the URL of the deployed application, such as the issuer of the identity provider. They are the application's own,
and not part of the conventions.

## Changing the conventions

A change to one of the conventions, such as an environment variable renamed, a migrate admin process which needs more
rights, or a field of the lines of `JsonLinesListener` renamed, needs a change to deploy-azure too. Describe it here,
label the pull request `breaking` with a section `## How to adapt` that names deploy-azure, and open an issue in
deploy-azure for it: the release opens issues only in the repositories whose poms use the libraries. Its tests fail on
the change when it raises `backend.version` to the release which has it, before a deployment would.
