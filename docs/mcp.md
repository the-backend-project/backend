# MCP server

The `mcp` module is the [Model Context Protocol](https://modelcontextprotocol.io) server of an application: it serves
the requests of the application's [HTTP inbox](http.md#inboxes) as tools to agents, and calls the application's API
when an agent calls a tool. Every inbox request with a [description](http.md#describing-inbox-requests), one matched by a method and a
path template, is a tool, and so is its [rollback](inbox.md#rollback), if it has one. An agent thereby calls the
application as any client of its API does, with an access token, and its requests are routed, deduplicated, authorized
and stored by the application's inbox as any are.

The MCP server of an application is an application of its own, packaged and deployed apart from the application it
calls, as the [backoffice](backoffice.md) is. It is a state machine of its own: every request it receives is an inbox
request, and every tool call an entity, which sends the request the call makes to the application's API by an
[outbox request](outbox.md) and answers the agent with the application's response. It stores nothing, so it runs
[without a database](databases.md#a-state-machine-without-a-database).

Kept apart, the MCP server doesn't add to the footprint or the attack surface of the application. It has no access to
the database: it calls the API, so a bug in it can't do more than a client of the API can. It can be deployed where
only the agents reach it, while the application serves its other clients, and as many instances as needed, as it keeps
nothing between requests. The application sees ordinary HTTP requests, which it stores in its event log as it stores
any, so the application's event log is the record of what the agents did.

The [hello world demo](hello-world.md#mcp-server) has one, `modules/apps/hello-world/mcp`.

## Tools

A tool is made from the `RequestDescription` of an inbox request (see [Describing inbox requests](http.md#describing-inbox-requests)):

| Of the tool        | Made from                                                                                                    |
|--------------------|--------------------------------------------------------------------------------------------------------------|
| Name               | The name of the inbox request, e.g. `PlaceOrder`, with any character MCP doesn't allow in a name replaced by `_` |
| Description        | The method and path, the events the processes trigger on which entities, with their `when(..)` descriptions, if the request is deduplicated, how to choose its message id, and, if its authorizer is one of [access tokens](http.md#access-tokens), that it requires a token, and with which scopes |
| Input schema       | A string for each parameter of the path, and `content`, the JSON content, if it has any                     |
| Annotations        | `readOnlyHint` for a `GET`, and `idempotentHint` for a `PUT`, a `DELETE` and a deduplicated request          |

The schema of `content` is the `schema()` of the content in the request's description, which the inbox's
[OpenAPI description](http.md#serving-an-openapi-description) has too. It is made from the content type of
`HttpInbox.jsonParser(..)` with Jackson's own introspection of the class, configured as the parser is, so the names, types and formats of its properties, and the values of its enums,
are those Jackson reads, its annotations included, e.g. `@JsonProperty`. The properties of an object are those Jackson
sets when it reads one: a property it only writes, such as a getter without a setter, isn't in the schema, and one it
only reads, such as one with `@JsonProperty(access = WRITE_ONLY)`, is. An object takes no properties but its own, as the
content is parsed failing on unknown properties, unless the class has a `@JsonAnySetter`. A
property is required if `@JsonProperty(required = true)`, `@NotNull`, `@NotEmpty` or `@NotBlank` says so, and the Bean
Validation constraints on sizes, patterns and bounds, e.g. `@Size`, `@Pattern` and `@Min`, are in the schema too, where
the application has Bean Validation. A class which refers to itself is an object of any properties where it recurs.

An inbox request whose content is parsed by a function of its own, which doesn't say what it takes, isn't a tool, nor is
one matched by a predicate, which has no description. Nor is a request deduplicated by a message id read otherwise than
from a parameter of its path, e.g. from a header, or a rollback given the message id so, as a call couldn't give it. The tools are listed in the order of the inbox requests, and two
tools of the same name are refused when the server is created.

The rollback of a request is the tool `Rollback` followed by the name of the request, e.g. `RollbackPlaceOrder`, which
takes the message id of the request it rolls back, and any other parameters of its path.

### Retries

An agent calls a tool again when it got no answer, and the request of a call may have been processed all the same. A
request deduplicated by a parameter of its path, `pathMessageId`, is safe to retry: the parameter is an argument of the
tool, which the description tells the agent to give a new unique value for a new request, and the same value when it
retries one. The application then processes the request once, and answers a retry with the response of the first
request (see [Deduplication](inbox.md#deduplication)).

As the inbox compares a retry with the first request, headers and body included, the requests of the tool calls carry
nothing which differs between calls, such as a correlation id, and the JSON body is written with its properties sorted,
so that a retry with the same content, its properties in another order, is sent as the same body. The application gives each request a correlation id of its own,
which the MCP server keeps from the response, by which a tool call is found in the application's event log.

## A tool call

The MCP server speaks the Streamable HTTP transport of the protocol at `/mcp`, versions `2025-11-25`, `2025-06-18` and
`2025-03-26`. Each request is answered with a single JSON response rather than a stream of events, and the server keeps
no sessions, so any instance can answer any request. It serves tools only.

1. The agent posts `tools/call` with the name of the tool and its arguments, which is an inbox request of the MCP
   server, `McpToolCallRequest`, on a new `McpToolCall`.
2. The tool call makes the request: its method, the path filled in from the arguments, each encoded as a segment of
   the path, and `content` as its JSON body. An argument `.` or `..` is refused, as a server or proxy normalizing the
   path would make it another one. A tool which doesn't exist is answered with a JSON-RPC error, and invalid
   arguments with an error of the tool, which the agent can correct.
3. An at-most-once outbox request, `McpToolRequest`, sends the request to the application at `APPLICATION_URL`, with the
   `Authorization` header of the agent's request.
4. The application's response is the result of the tool: its body as text, and as structured content too if it is a
   JSON object. A response of status 400 or more is an error of the tool, with the status in the text, so the agent
   sees e.g. why the application found the content invalid. The status is in the text too if the response has no
   body, and so is its `Location`, if it has one, e.g. of a resource the request created.

### Authorization

The MCP server doesn't authorize the agents itself: it passes the access token on, and the application authorizes the
request with the [authorizer](http.md#access-tokens) of its inbox request, as it authorizes
any. A refusal of the token, a 401 or 403 with a `WWW-Authenticate` challenge, is the response to the agent's request
itself, with the challenge, rather than an error of the tool, so that the MCP client gets a token, or one with more
scope, and calls again. The tokens must therefore be ones the application accepts. A DPoP proof is bound to the URL it
is sent to, which isn't the application's, so the tools take bearer tokens.

An MCP client gets a token by itself, as the [authorization of
MCP](https://modelcontextprotocol.io/specification/2025-11-25/basic/authorization) describes, from an MCP server
configured as a protected resource of OAuth 2.0 with `MCP_RESOURCE` and `MCP_AUTHORIZATION_SERVERS`:

- It serves the metadata of the resource ([RFC 9728](https://www.rfc-editor.org/rfc/rfc9728)) at the well-known URL
  of its resource identifier, the well-known path inserted between the host and the path, e.g.
  `https://mcp.orders.example.com/.well-known/oauth-protected-resource/mcp` for
  `https://mcp.orders.example.com/mcp`. The metadata has the resource identifier, the authorization servers, the
  scopes the tools require, of the descriptions of their inbox requests, that the tokens are sent in the
  `Authorization` header, and the name of the server, e.g. "Orders MCP server". It is served at the well-known path
  followed by any path, or none, as a proxy in front may serve the server under a path of its own, and to any client,
  without a token.
- It answers a request to `/mcp` without an `Authorization` header, `initialize` included, with 401 Unauthorized and the
  challenge `Bearer resource_metadata="…"`, the URL of the metadata, so that the client gets a token when it connects
  rather than when it first calls a tool. It doesn't verify the token itself, which the application does, when a tool
  is called.
- It adds the URL of the metadata to the `Bearer` challenge of a refusal of the application, e.g.
  `Bearer resource_metadata="…", realm="orders", error="insufficient_scope", scope="orders"`, so that the client finds
  where to get a token with more scope.

The client asks the authorization server for a token for the resource identifier, its `resource`
([RFC 8707](https://www.rfc-editor.org/rfc/rfc8707)), so the tokens have it as their audience. MCP says a server only
accepts tokens issued for it, and doesn't pass a token on to another API. The MCP server and the application together are
the resource the tokens are for: the MCP server is a front of the application's API, which stores nothing and has no
access of its own. So the application accepts the resource identifier as an audience too, with an
`AccessTokenVerifier` of both its own audience and the MCP server's (see [Access tokens](http.md#access-tokens)):

```java
var verifier = AccessTokenVerifier.fetchingKeys(
    URI.create("https://idp.example.com/.well-known/jwks.json"),
    URI.create("https://idp.example.com"),
    Set.of("orders-api", "https://mcp.orders.example.com/mcp"),
    Clock.systemUTC()
);
```

An MCP server without `MCP_RESOURCE` is not a protected resource. It serves no metadata, and passes on requests without
a token, which suits an application whose requests need none, such as the [hello world demo](hello-world.md#mcp-server).

A request with an `Origin` header, which a browser sends, is refused with 403 Forbidden unless the origin is one of
`MCP_ALLOWED_ORIGINS`, so a web page the user visits can't call the tools, e.g. of an MCP server on the user's own
machine. A client which isn't a browser sends no `Origin`.

## Model

| Entity           | Description |
|------------------|-------------|
| `McpToolCall`    | A call of a tool: the call, with the tool and its arguments, the request sent, and the application's response, or why there is none. |
| `McpToolRequest` | The request of a tool call to the application, an at-most-once [outbox](outbox.md) request which is [not stored](outbox.md#requests-not-stored), as the application stores the request and its response. |
| `McpMessage`     | A request which isn't a tool call: `initialize`, `ping`, `tools/list`, a notification, the health check, the metadata of the resource, or a request without the access token a protected resource needs. |

All are [entities of the session only](entities.md#events-and-entities-not-stored), and the inbox requests of the tool
calls and the messages are [not stored](inbox.md#requests-not-stored) either, so nothing is stored.

<object data="../images/com.github.thxmasj.backend.mcp.McpToolCall.svg" type="image/svg+xml"></object>

[Open the diagram in full size](images/com.github.thxmasj.backend.mcp.McpToolCall.svg)

The outcomes of a tool call are event types of their own, for the [monitoring](monitoring.md): `Tool response
received` with any status the application answers, `Tool call rejected` for a tool which doesn't exist or invalid
arguments, and, as [warnings](monitoring.md#severity), `Tool request not sent` when the application couldn't be reached
and `Tool response missing` when it didn't answer within `MCP_TOOL_TIMEOUT`, so whether it processed the request is
unknown. The agent gets an error of the tool in each case. The `JsonLinesListener` writes them to stdout, with
`"stored":false`, as it writes every event (see [The lines](monitoring.md#the-lines)), and without their data, so
without the arguments and the access tokens.

## The MCP server of an application

An application's MCP server is a module of its own, which depends on the module of the application's API for its inbox
requests, and on `mcp` (see [Modules of an app](apps.md#modules-of-an-app)). Its main method runs `McpServerApp` with the
name of the application and its HTTP inbox:

```java
public static void main(String[] args) {
  McpServerApp.run("Orders", Api.Inbox, System.getenv());
}
```

The API exports the package of its inbox to the module of the MCP server, e.g.
`exports com.example.orders.api to com.example.orders.mcp;`. The MCP server is built and deployed like the
[apps](apps.md): a native executable in an image built from `scratch`, but with no migrate admin process, as it has
no schema. It names itself
after the application to the agents, e.g. "Orders MCP server". `McpServer` gives the model of its state machine, which
`McpServerApp` runs without a database and with no filter in front of its inbox.

## Running

`<app>-mcp` serves the MCP server on `$PORT` until terminated. It connects to nothing when it starts, the application
included, which it calls only when a tool is called. The Compose file of
the [hello world demo](hello-world.md#mcp-server) runs its MCP server next to it, on port 8082. Its image is built from
the repository root:

```shell
docker build -f modules/apps/hello-world/mcp/Dockerfile -t hello-world-mcp .
```

A release publishes it too (see [The images of a release](deployment.md#the-images-of-a-release)).

## Configuration

The MCP server is configured by environment variables:

| Variable | Default | Description |
|---|---|---|
| `PORT` | `8080` | Port to serve HTTP on |
| `APPLICATION_URL` | | The URL of the application's API, to which the paths of the requests are appended, e.g. `https://orders.example.com`. Required. |
| `MCP_ALLOWED_ORIGINS` | | The origins of the web pages which may call the tools, separated by commas, e.g. `https://agent.example.com` |
| `MCP_RESOURCE` | | The resource identifier of the MCP server as a [protected resource](#authorization): the URL the agents connect to it at, e.g. `https://mcp.orders.example.com/mcp`, which the access tokens are issued for. Requires `MCP_AUTHORIZATION_SERVERS`. |
| `MCP_AUTHORIZATION_SERVERS` | | The issuer identifiers of the authorization servers the agents get their access tokens from, separated by commas, e.g. `https://idp.example.com`. Requires `MCP_RESOURCE`. |
| `MCP_TOOL_TIMEOUT` | `PT25S` | How long the application may take to answer the request of a tool call, as an ISO 8601 duration. The MCP server answers its requests within this and 5 seconds more. |
