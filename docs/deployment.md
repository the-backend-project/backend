# Deploying the applications

The [apps](apps.md) are deployed to [Azure Functions](https://learn.microsoft.com/azure/azure-functions/), with a
serverless Azure SQL database, by [deploy-azure](https://github.com/the-backend-project/deploy-azure): a
[Pulumi](https://www.pulumi.com) program, and a library for Pulumi programs, in a repository of its own. It deploys any
other application that follows the same conventions too. Its README describes how to deploy the
[hello world demo](hello-world.md) and the [identity provider](identity-provider.md), what is deployed, how the
application and its migrate admin process log in to the database, and its configuration.

This page describes the conventions: what a deployment relies on an application to do. The apps of this repository
define them, and deploy-azure relies on them, so a change to one of them changes the interface between the two
repositories. deploy-azure's tests check them against a release of the libraries, the one in `backend.version` of its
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

## The lines for monitoring

The application writes its events to stdout with `JsonLinesListener` of the core module (see
[Monitoring](monitoring.md)), which the Functions host collects in Application Insights. The alerts of the deployment
count the lines of severity `WARNING`, `ERROR` and `CRITICAL`, by `entityType` and `eventType`, and show their
`entityId`, `eventNumber`, `correlationId` and `message`. Those are the fields of the lines the alerts rely on, as
`JsonLinesListener` writes them.

## Other settings

Other environment variables of an application are set in the deployment's configuration, as plain values, as secrets,
or as the URL of the deployed application, such as the issuer of the identity provider. They are the application's own,
and not part of the conventions.

## Changing the conventions

A change to one of the conventions, such as an environment variable renamed, a migrate admin process which needs more
rights, or a field of the lines of `JsonLinesListener` renamed, needs a change to deploy-azure too. Describe it here,
and open an issue in deploy-azure for it. Its tests fail on the change when it raises `backend.version` to the release
which has it, before a deployment would.
