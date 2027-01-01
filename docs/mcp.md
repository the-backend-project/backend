# MCP server

The `mcp` module is the [Model Context Protocol](https://modelcontextprotocol.io) server of an application: it serves
the requests of the application's [HTTP inbox](http.md#inboxes) as tools to agents, and calls the application's API
when an agent calls a tool. Every inbox request with a [description](http.md#describing-inbox-requests), one matched by a method and a
path template, is a tool, and so is its [rollback](inbox.md#rollback), if it has one. An agent thereby calls the
application as any client of its API does, with an access token of the user it acts for, and its requests are routed,
deduplicated, authorized and stored by the application's inbox as any are.

The MCP server of an application is an application of its own, packaged and deployed apart from the application it
calls, as the [backoffice](backoffice.md) is. It is a state machine of its own: every request it receives is an inbox
request, and every tool call an entity, which sends the request the call makes to the application's API by an
[outbox request](outbox.md) and answers the agent with the application's response. It stores nothing but, as a
[protected resource](#authorization), when it last asked each agent for a new token (see
[Refusals of the agent's token](#refusals-of-the-agents-token)), so an MCP server which isn't one runs
[without a database](databases.md#a-state-machine-without-a-database).

Kept apart, the MCP server doesn't add to the footprint or the attack surface of the application. It has no access to
the database: it calls the API, so a bug in it can't do more than a client of the API can. It can be deployed where
only the agents reach it, while the application serves its other clients, and as many instances as needed, as it keeps
nothing between requests in memory. The application sees ordinary HTTP requests, which it stores in its event log as it stores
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
3. If the application authorizes the request, by the description of its inbox request, an at-most-once outbox
   request, `McpTokenExchange`, exchanges the agent's access token for one for the application at the authorization
   server. Only an MCP server which is a [protected resource](#authorization) has such tools.
4. An at-most-once outbox request, `McpToolRequest`, sends the request to the application at `APPLICATION_URL`, with
   the token for the application, if there is one.
5. The application's response is the result of the tool: its body as text, and as structured content too if it is a
   JSON object. A response of status 400 or more is an error of the tool, with the status in the text, so the agent
   sees e.g. why the application found the content invalid. The status is in the text too if the response has no
   body, and so is its `Location`, if it has one, e.g. of a resource the request created.

### Authorization

An MCP server configured as a protected resource of OAuth 2.0, with the `MCP_*` variables of the authorization (see
[Configuration](#configuration)), requires an access token of the agents, which an MCP client gets by itself, as the
[authorization of MCP](https://modelcontextprotocol.io/specification/2025-11-25/basic/authorization) describes, and
exchanges it for a token for the application when a tool is called:

- It serves the metadata of the resource ([RFC 9728](https://www.rfc-editor.org/rfc/rfc9728)) at the well-known URL
  of its resource identifier, `MCP_RESOURCE`, the well-known path inserted between the host and the path, e.g.
  `https://mcp.orders.example.com/.well-known/oauth-protected-resource/mcp` for
  `https://mcp.orders.example.com/mcp`. The metadata has the resource identifier, the authorization server, the
  scopes the tools require, of the descriptions of their inbox requests, that the tokens are sent in the
  `Authorization` header, and the name of the server, e.g. "Orders MCP server". It is served at the well-known path
  followed by any path, or none, as a proxy in front may serve the server under a path of its own, and to any client,
  without a token.
- It requires a bearer token of every request to `/mcp`, `initialize` included, so that the client gets a token when
  it connects rather than when it first calls a tool. The client asks the authorization server for a token for the
  resource identifier, its `resource` ([RFC 8707](https://www.rfc-editor.org/rfc/rfc8707)), and the MCP server
  verifies it as the [authorizers of access tokens](http.md#access-tokens) of an inbox do, with the keys of
  `MCP_JWKS_URI`: a token of `MCP_AUTHORIZATION_SERVER` whose audience is the resource identifier. A request without a
  valid one is refused as an inbox refuses it, with 401 Unauthorized and a challenge pointing to the metadata, e.g.
  `Bearer resource_metadata="…", error="invalid_token", error_description="…"`, or just
  `Bearer resource_metadata="…"` without a token.
- A call of a tool whose inbox request has an authorizer, of access tokens or any other, exchanges the agent's token
  for a token for the application, `MCP_APPLICATION_AUDIENCE`, by the token exchange of
  [RFC 8693](https://www.rfc-editor.org/rfc/rfc8693), at `MCP_TOKEN_ENDPOINT`, as a client of its own,
  `MCP_CLIENT_ID`, authenticated with its secret, `MCP_CLIENT_SECRET`, by HTTP Basic. It asks for the scopes the tool
  requires, so that the token for the application allows no more than the tool needs. Of a tool which names none, it
  asks for no scope, so that the token gets all the scopes of the agent's, as the
  [identity provider](https://github.com/the-backend-project/identity-provider/blob/main/docs/identity-provider.md#token-exchange)
  gives it. RFC 8693 leaves the scope of an exchange without one to the authorization server, so another authorization
  server must give it the scopes of the subject token too, rather than e.g. the client's default scopes, which may be
  more than the agent's. Asking for the agent's scopes instead would be refused by an authorization server which
  doesn't allow all of them for the application's audience, e.g. those of OpenID Connect or of the MCP server. It takes a token of the `token_type` `Bearer` only, and of the `issued_token_type` of an access token if the
  response names one, as the application would refuse one bound to a key, e.g. by DPoP. The token is of the same user, and names the MCP server as the actor, `act`,
  so the application sees who the request is for and which service it came through. A call of a tool whose request
  has no authorizer sends the application no token, and doesn't wait on the authorization server.

The MCP server never passes the agent's token on, as MCP forbids: a token is for the resource it was issued for, and
the application accepts only the tokens for itself. It doesn't take DPoP-bound tokens either, as the authorization of
MCP has bearer tokens only. Its own exchanges are not bound by DPoP yet, and it sends the application the token it
got as a bearer token, so it doesn't start if the inbox request of a tool takes only tokens bound by DPoP, as of
`HttpInbox.dpopToken(..)`, as the application would refuse every call of it.

The [identity provider](https://github.com/the-backend-project/identity-provider/blob/main/docs/identity-provider.md#token-exchange)
registers the MCP server as a client with its resource identifier as its `resource`, so that the agents get tokens for
it, and the application as a target it may exchange tokens for:

```json
{"client_id": "orders-mcp", "resource": "https://mcp.orders.example.com/mcp", "grant_types": ["urn:ietf:params:oauth:grant-type:token-exchange"], "token_exchange_targets": ["https://orders.example.com"]}
```

### Refusals of the agent's token

The agent learns of a refusal by the challenge of the response to its request, rather than by an error of the tool,
so that the MCP client gets a token, or one with more scope, and calls again:

- If the authorization server refuses the agent's token as invalid, the call is answered with 401 and the error
  `invalid_token`. The MCP server verified the token, but not whether it has been revoked since, from which only a new
  token recovers. The authorization server says so with `invalid_token`, or with `invalid_grant`, the error of
  [RFC 6749](https://www.rfc-editor.org/rfc/rfc6749#section-5.2) for a grant which is invalid, expired or revoked,
  which the identity provider and most authorization servers answer an invalid subject token with. Some answer
  `invalid_grant` of a token their policy refuses too, e.g. of an actor they don't allow, which a new token doesn't
  change. So if the agent's token refused with `invalid_grant` was issued (`iat`) after the MCP server asked the same
  client and user for a new token, within 10 minutes, a new token didn't help, and the call is answered as a failed
  token exchange instead, rather than the client getting a new token again and again. A token issued up to 10 seconds
  before is taken as a new one too, as its `iat` has whole seconds of the authorization server's clock, which may be
  behind, and a token without `iat` can't be told from a new one. After 10 minutes, the client is asked for a new token
  again, e.g. for one revoked since. The MCP server stores when it asked each client and user for a new token, in its
  database, as the call with the new token may come to another instance: the first time within the 10 minutes only, so
  that a call still in flight with the old token doesn't move the time the new token is compared with, and an agent
  whose tokens are refused again and again stores a refusal every 10 minutes at most. An `invalid_token`, which says the
  token is invalid rather than the policy refuses it, is answered with the challenge without reading or storing
  anything. The client and user are all the MCP server knows of the agent, so the installations of a client which
  share a client id, e.g. one of a [client ID metadata document](https://modelcontextprotocol.io/specification/2025-11-25/basic/authorization),
  are one agent: after another installation of the user was asked for a new token, a token of another one revoked
  within the 10 minutes is answered as a failed token exchange, until they are over.
- An `invalid_request` isn't answered with a challenge, though RFC 8693 answers an invalid subject token with it, as
  authorization servers answer requests they don't take by their policy with it too, e.g. of a client or an audience
  their configuration doesn't allow, which the MCP server can't tell apart, and the client would get a new token again
  and again.
- If the agent's token lacks any of the scopes of the tool, as the MCP server verified it, it isn't exchanged, and the
  call is answered with 403 and the error `insufficient_scope`, with the scopes of the tool, e.g.
  `Bearer resource_metadata="…", error="insufficient_scope", error_description="…", scope="orders"`.
- If the application refuses the token for lack of scope with its `Bearer` challenge, of a tool which names none, so
  that the token exchanged has the scopes of the agent's, and the agent's token lacks any of the scopes the challenge
  names, the response is the application's 403, with its `Bearer` challenge only and the URL of the metadata added,
  e.g. `Bearer resource_metadata="…", realm="orders", error="insufficient_scope", scope="orders"`. The challenges of
  other schemes, e.g. `DPoP`, are left out, as the MCP server takes bearer tokens only. A `resource_metadata` of
  the application's own, as a protected resource itself, is replaced by the MCP server's, as the client gets its tokens
  for the MCP server.

A challenge for lack of scope names the scopes the agent's token has too, followed by those it lacks, e.g.
`scope="orders orders:cancel"` for a token with `orders` calling a tool which requires `orders:cancel`, as the MCP
client asks for the scopes of the challenge, so that it keeps those it has rather than getting a token for each tool in
turn.

Any other refusal is an error of the tool, which the agent can't correct with another token: of the token exchange,
e.g. as the MCP server may not exchange tokens for the application, and of the application, e.g. a 401 for the token
the MCP server got, `invalid_request`, and `invalid_scope`, as the agent's token has the scopes asked for, and a
token which isn't a bearer access token. So is a refusal for lack of scopes the agent's token has, as the authorization server's policy keeps
them from the token exchanged, which another token of the agent doesn't change, and the application's refusal for
lack of scope of a tool which names scopes, as the token exchanged has those of the tool only, whatever another token
of the agent has. Otherwise the client would get a new token again and again.
The text of the error has the status and the error, e.g. `400 invalid_target`, but not its description, which is for
the MCP server, as a client of the authorization server, and may tell of its configuration, e.g. the audiences it may
exchange tokens for. The authorization server's own log tells why it refused, as the identity provider's event log
does. An authorization
server which answers 5xx or 429, e.g. a proxy in front while it restarts, is unavailable, and the error
says the tool may be called again.

An MCP server without the `MCP_*` variables of the authorization is not a protected resource. It serves no metadata,
takes requests without a token, and sends the application none, which suits an application whose requests need none,
such as the [hello world demo](hello-world.md#mcp-server). It doesn't start if the inbox request of a tool has an
authorizer, of access tokens or any other, as the application would refuse every call of it.

A request with an `Origin` header, which a browser sends, is refused with 403 Forbidden unless the origin is one of
`MCP_ALLOWED_ORIGINS`, so a web page the user visits can't call the tools, e.g. of an MCP server on the user's own
machine. A client which isn't a browser sends no `Origin`.

## Model

| Entity           | Description |
|------------------|-------------|
| `McpToolCall`    | A call of a tool: the call, with the tool and its arguments, the token exchange and its response, the request sent, and the application's response, or why there is none. |
| `McpTokenExchange` | The token exchange of a tool call at the authorization server, an at-most-once [outbox](outbox.md) request which is [not stored](outbox.md#requests-not-stored). |
| `McpToolRequest` | The request of a tool call to the application, an at-most-once [outbox](outbox.md) request which is [not stored](outbox.md#requests-not-stored), as the application stores the request and its response. |
| `McpMessage`     | A request which isn't a tool call: `initialize`, `ping`, `tools/list`, a notification, the health check or the metadata of the resource. |
| `McpTokenRefusals` | When the MCP server of a protected resource asked an agent, a client and the user it acts for, for a new token, as the authorization server refused its token: `Token refusal recorded` the first time within 10 minutes, and `Token refusal repeated`, not stored, after. It is stored, and found by the agent, the id `Agent claimed` of `McpIds`, a SHA-256 of the client id and the subject. |

All but `McpTokenRefusals` are [entities of the session only](entities.md#events-and-entities-not-stored), and the inbox
requests of the tool calls and the messages are [not stored](inbox.md#requests-not-stored) either, so nothing else is
stored. Only a protected resource exchanges tokens, so an MCP server which isn't one has neither `McpTokenRefusals` nor
the transitions of a tool call exchanging a token, and stores nothing.

<object data="../images/com.github.thxmasj.backend.mcp.McpToolCall.svg" type="image/svg+xml"></object>

[Open the diagram in full size](images/com.github.thxmasj.backend.mcp.McpToolCall.svg)

The outcomes of a tool call are event types of their own, for the [monitoring](monitoring.md): `Tool response
received` with any status the application answers, `Tool call rejected` for a tool which doesn't exist or invalid
arguments, and, as [warnings](monitoring.md#severity), `Tool request not sent` when the application couldn't be reached
and `Tool response missing` when it didn't answer within `MCP_TOOL_TIMEOUT`, so whether it processed the request is
unknown. The agent gets an error of the tool in each case. The token exchange of a protected resource has its own:
`Access token scope insufficient` when the agent's token lacks the scopes of the tool, which isn't exchanged then and
is answered with a challenge; as warnings, `Access token refused` when the authorization server refused the agent's token, which is
answered with a challenge too, with `Token refusal recorded` stored the first time within 10 minutes, `Token exchange not sent` when the authorization server couldn't be reached, `Token
response missing` when it didn't answer within 5 seconds, and `Authorization server unavailable` when it answered 5xx
or 429; and as an [error](monitoring.md#severity) `Token exchange failed` when it refused the exchange otherwise, e.g.
as the MCP server may not exchange tokens for `MCP_APPLICATION_AUDIENCE`, or refused a new token of the agent with
`invalid_grant` too, or issued a token which isn't a bearer access token, which only the configuration can correct, and
which the authorization server's event log tells more of, as the identity provider's records why it refused a token
exchange. The tool may be called again after a warning, as the request to the application wasn't sent. The `JsonLinesListener` writes them to stdout, with
`"stored":false`, as it writes every event (see [The lines](monitoring.md#the-lines)), and without their data, so
without the arguments and the access tokens.

## The MCP server of an application

An application's MCP server is a module of its own, which depends on the module of the application's API for its inbox
requests, and on `mcp` (see [Modules of an app](apps.md#modules-of-an-app)). Its main method runs `McpServerApp` with the
name of the application and its HTTP inbox:

```java
public static void main(String[] args) {
  McpServerApp.run("Orders", Api.Inbox, args, System.getenv());
}
```

The API exports the package of its inbox to the module of the MCP server, e.g.
`exports com.example.orders.api to com.example.orders.mcp;`. The MCP server is built and deployed like the
[apps](apps.md): a native executable in an image built from `scratch`, with a migrate admin process, which creates the
schema of a protected resource. An MCP server which isn't one has no schema, and no migrate admin process. A protected
resource depends on the module of its database too, e.g. `database-mssql`, which the core finds with the service
loader (see [Databases](databases.md)), and its module requires it. It names itself after the application to the
agents, e.g. "Orders MCP server". `McpServer` gives the model of its state machine, which `McpServerApp` runs with no
filter in front of its inbox, in the database of a protected resource, and without a database otherwise.

## Running

- `<app>-mcp` (or `<app>-mcp serve`) serves the MCP server on `$PORT` until terminated. It doesn't connect to the
  application when it starts, which it calls only when a tool is called. A protected resource fetches the keys of the
  authorization server, and connects to its database, when it starts, and exits if it can't. It exits too if it isn't a
  protected resource but the inbox request of a tool has an authorizer.
- `<app>-mcp migrate` creates the schema of a protected resource, as the migrate admin process of the apps does (see
  [The migrate admin process](schema-creation.md#the-migrate-admin-process)), and exits.
 The Compose file of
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
| `APPLICATION_URL` | | The URL of the application's API, to which the paths of the requests are appended, e.g. `https://orders.example.com`. Required. Of a protected resource, an https URL, or http on localhost, as the tokens the MCP server exchanged are sent to it. |
| `MCP_ALLOWED_ORIGINS` | | The origins of the web pages which may call the tools, separated by commas, e.g. `https://agent.example.com` |
| `MCP_TOOL_TIMEOUT` | `PT25S` | How long the application may take to answer the request of a tool call, as an ISO 8601 duration. The MCP server answers its requests within this and 5 seconds more, and 5 more for the token exchange of a protected resource. |

The variables of the [authorization](#authorization) make the MCP server a protected resource. They are required
together, or none of them:

| Variable | Description |
|---|---|
| `MCP_RESOURCE` | The resource identifier of the MCP server: the URL the agents connect to it at, e.g. `https://mcp.orders.example.com/mcp`, which the agents' tokens are issued for. An https URL, or http on `localhost`, as the agents send their tokens to it. |
| `MCP_AUTHORIZATION_SERVER` | The issuer identifier of the authorization server, e.g. `https://idp.example.com`. An https URL, or http on `localhost`. |
| `MCP_JWKS_URI` | Where the keys of the authorization server are, which the agents' tokens are verified with, e.g. `https://idp.example.com/.well-known/jwks.json`. An https URL, or http on `localhost`, as anyone who can change the keys on the way can make tokens. |
| `MCP_TOKEN_ENDPOINT` | The token endpoint of the authorization server, where the tokens are exchanged, e.g. `https://idp.example.com/token`. An https URL, or http on `localhost`, as the secret and the agents' tokens are sent to it. |
| `MCP_CLIENT_ID` | The client id of the MCP server at the authorization server |
| `MCP_CLIENT_SECRET` | The secret of the MCP server |
| `MCP_APPLICATION_AUDIENCE` | The audience of the tokens the application accepts, its resource identifier or client id, e.g. `https://orders.example.com` |

A protected resource stores the [refusals of the agents' tokens](#refusals-of-the-agents-token) in a database of its
own, or a schema of its own in the application's. An MCP server which isn't a protected resource reads none of these:

| Variable | Default | Description |
|---|---|---|
| `DATABASE` | `mssql` | `mssql` or `pgsql` |
| `DATABASE_HOST`, `DATABASE_PORT`, `DATABASE_NAME`, `DATABASE_AUTHENTICATION`, `DATABASE_USER`, `DATABASE_PASSWORD`, `DATABASE_ACCESS_TOKEN`, `DATABASE_TRUST_SERVER_CERTIFICATE`, `DATABASE_POOL_SIZE`, `DATABASE_QUERY_TIMEOUT_SECONDS` | | The database, and how the MCP server logs in to it, as for the [hello world demo](hello-world.md#configuration). Required. |
| `DATABASE_SCHEMA` | `mcp` | The MCP server's schema |
| `DATABASE_ROLE` | | The MCP server's role, given access to its schema. Required by `migrate` only. |
| `MIGRATE_TIMEOUT_SECONDS` | `180` | How long `migrate` may take, waiting for the database included (see [Waiting for the database](schema-creation.md#waiting-for-the-database)) |
