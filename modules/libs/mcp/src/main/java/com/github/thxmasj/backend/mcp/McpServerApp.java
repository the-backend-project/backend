package com.github.thxmasj.backend.mcp;

import com.github.thxmasj.backend.core.JsonLinesListener;
import com.github.thxmasj.backend.core.Migration;
import com.github.thxmasj.backend.core.StateMachine;
import com.github.thxmasj.backend.core.database.DataSourceBuilder;
import com.github.thxmasj.backend.core.database.Database;
import com.github.thxmasj.backend.core.database.DatabaseClient;
import com.github.thxmasj.backend.http.inbox.HttpInbox;
import com.github.thxmasj.backend.http.inbox.HttpServer;
import com.github.thxmasj.backend.http.inbox.NettyHttpServer;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;

/// Runs the MCP server of an application as an application of its own, following the conventions of the apps: it is
/// configured by environment variables, and serves HTTP on `$PORT` until terminated.
///
/// An application's MCP server is a module of its own, depending on the module of the application's API for its inbox
/// requests, whose main method is one line:
///
/// ```java
/// public static void main(String[] args) {
///   McpServerApp.run("Orders", Api.Inbox, args, System.getenv());
/// }
/// ```
///
/// - `serve` (the default) serves the MCP server at `/mcp`, and sends the requests of the tool calls to the application
///   at `APPLICATION_URL`, with tokens exchanged at `MCP_TOKEN_ENDPOINT` if it is a protected resource (see
///   [McpServer.ProtectedResource]).
/// - `migrate`, as an administrator, creates the schema of a protected resource, `DATABASE_SCHEMA`, `mcp` by default,
///   for the role `DATABASE_ROLE`, and exits (see [Migration]).
///
/// An MCP server which is a protected resource stores when it last asked each agent for a new token, as the
/// authorization server refused its token, so that it doesn't ask again and again if the authorization server refuses
/// the new ones too. It needs a database then, configured by the `DATABASE_*` variables, whose module the application's
/// MCP server depends on, as the core finds it with the service loader, e.g. `database-mssql`. An MCP server which
/// isn't a protected resource stores nothing, needs no database, and has no migrate admin process.
public final class McpServerApp {

  /// The schema of a protected resource, unless `DATABASE_SCHEMA` gives another
  private static final String DefaultSchema = "mcp";

  private McpServerApp() {}

  /// What the MCP server app is configured to serve with, by environment variables (12-factor III)
  ///
  /// @param server  where the application is, who may call the tools, and how the tool calls are authorized
  /// @param storage the database of a protected resource, or empty if the server isn't one, which stores nothing
  public record Config(int port, McpServer.Config server, Optional<Storage> storage) {

    /// The settings of the database, `DATABASE_*`, only of a protected resource
    public static Config fromEnvironment(Map<String, String> env) {
      McpServer.Config server = McpServer.Config.fromEnvironment(env);
      return new Config(
          Integer.parseInt(env.getOrDefault("PORT", "8080")),
          server,
          server.protectedResource().isPresent() ? Optional.of(Storage.fromEnvironment(env)) : Optional.empty()
      );
    }

  }

  /// The database of a protected resource
  ///
  /// @param database the name of the database, `mssql` or `pgsql`
  /// @param schema   the schema, which the migrate admin process created
  public record Storage(String database, DatabaseClient.Config databaseConfig, String schema) {

    public static Storage fromEnvironment(Map<String, String> env) {
      String database = env.getOrDefault("DATABASE", "mssql");
      return new Storage(
          database,
          DatabaseClient.Config.fromEnvironment(env, database),
          env.getOrDefault("DATABASE_SCHEMA", DefaultSchema)
      );
    }

  }

  /// Runs the command of the arguments, `serve` or `migrate`. Exits the process if serving fails to start.
  ///
  /// @param service          the name of the application, e.g. `Hello world`
  /// @param applicationInbox the HTTP inbox of the application, whose requests with a description are tools
  public static void run(String service, HttpInbox applicationInbox, String[] args, Map<String, String> env) {
    switch (args.length == 0 ? "serve" : args[0]) {
      case "serve" -> serve(service, applicationInbox, env);
      // Reads only the settings of the database, and waits for it if it is not available yet
      case "migrate" -> Migration.run(env, DefaultSchema);
      default -> {
        System.err.println("Usage: mcp-server [serve|migrate]");
        System.exit(2);
      }
    }
  }

  /// Serves the MCP server until the process is terminated. Exits the process if serving fails to start.
  private static void serve(String service, HttpInbox applicationInbox, Map<String, String> env) {
    long t0 = System.nanoTime();
    HttpServer.Listening server;
    StateMachine stateMachine;
    McpServer mcpServer;
    try {
      Config config = Config.fromEnvironment(env);
      mcpServer = new McpServer(service, config.server(), applicationInbox.requests());
      stateMachine = stateMachine(config, mcpServer);
      server = serve(config, stateMachine, mcpServer);
    } catch (RuntimeException e) {
      // The workers of a state machine with a database would keep the process running without serving
      e.printStackTrace();
      System.exit(1);
      return;
    }
    System.out.println("Serving the tools " + mcpServer.toolNames());
    System.out.println("Listening on port " + server.port() + " after " + Duration.ofNanos(System.nanoTime() - t0).toMillis() + " ms");
    // A container runtime stops the process with SIGTERM, which runs the shutdown hooks
    Runtime.getRuntime().addShutdownHook(new Thread(() -> {
      try {
        server.close();
        System.out.println("Stopped listening");
      } catch (RuntimeException e) {
        System.err.println("Failed to stop listening: " + e);
      }
      try {
        stateMachine.close();
        System.out.println("Stopped state machine");
      } catch (Exception e) {
        System.err.println("Failed to stop state machine: " + e);
      }
    }));
    server.awaitClosed();
  }

  /// The MCP server's own state machine: of a protected resource, in its schema of the database, where the refusals of
  /// the agents' tokens are stored, and otherwise without a database, as it stores nothing. It writes the events to
  /// stdout for monitoring, e.g. the requests the application couldn't be reached for.
  public static StateMachine stateMachine(Config config, McpServer mcpServer) {
    if (config.storage().isEmpty())
      return StateMachine.builder(mcpServer.inbox().entityTypes()).listener(new JsonLinesListener()).build();
    Storage storage = config.storage().get();
    // The schema is created by the migrate admin process. The model has no delayed or conditional triggers, so the
    // workers firing them would only query the database, which then never pauses, e.g. a serverless one.
    return StateMachine.builder(
            mcpServer.inbox().entityTypes(),
            new DataSourceBuilder(Database.named(storage.database()), storage.databaseConfig()).buildPooled(),
            storage.schema()
        )
        .disableDelayedWorker()
        .disableConditionalWorker()
        .clock(Clock.systemUTC())
        .listener(new JsonLinesListener())
        .build();
  }

  /// Serves the MCP server: every request goes to the inbox of its state machine. A request may wait for the
  /// application as long as the tool timeout, and a few seconds more for the MCP server to answer it.
  public static HttpServer.Listening serve(Config config, StateMachine stateMachine, McpServer mcpServer) {
    return new NettyHttpServer(stateMachine, mcpServer.inbox(), responseTimeout(config.server()))
        .listen(config.port());
  }

  /// The response timeout of the MCP server's listener, longer than the tool timeout and the timeout of the token
  /// exchange before it together, as the timeout of a request not stored must be at least a second shorter than the
  /// response timeout
  static Duration responseTimeout(McpServer.Config config) {
    Duration exchange = config.protectedResource().isPresent() ? Calls.exchangeTimeout : Duration.ZERO;
    return config.toolTimeout().plus(exchange).plusSeconds(5);
  }

}
