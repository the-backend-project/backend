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
import javax.sql.DataSource;

/// Runs the MCP server of an application as an application of its own, following the conventions of the apps: it is
/// configured by environment variables, serves HTTP on `$PORT` until terminated, and has a migrate admin process.
///
/// An application's MCP server is a module of its own, depending on the module of the application's API for its inbox
/// requests, whose main method is one line:
///
/// ```java
/// public static void main(String[] args) {
///   McpServerApp.run("Orders", "orders", Api.Inbox, args, System.getenv());
/// }
/// ```
///
/// - `serve` (the default) serves the MCP server at `/mcp`, with its tool calls in its own schema, `DATABASE_SCHEMA`,
///   and sends the requests of the tool calls to the application at `APPLICATION_URL`.
/// - `migrate`, as an administrator, creates the MCP server's schema for the role `DATABASE_ROLE`. It reads only the
///   settings of the database, and waits for the database if it is not available yet (see [Migration]).
public final class McpServerApp {

  private McpServerApp() {}

  /// What the MCP server app is configured to serve with, by environment variables (12-factor III)
  ///
  /// @param database the name of the database, `mssql` or `pgsql`
  /// @param schema   the MCP server's own schema, with its tool calls
  /// @param server   where the application is, and who may call the tools
  public record Config(
      int port,
      String database,
      DatabaseClient.Config databaseConfig,
      String schema,
      McpServer.Config server
  ) {

    /// @param defaultApplicationSchema the application's default schema. The MCP server's own schema defaults to it
    ///                                 with `_mcp` added.
    public static Config fromEnvironment(Map<String, String> env, String defaultApplicationSchema) {
      String database = env.getOrDefault("DATABASE", "mssql");
      return new Config(
          Integer.parseInt(env.getOrDefault("PORT", "8080")),
          database,
          DatabaseClient.Config.fromEnvironment(env, database),
          env.getOrDefault("DATABASE_SCHEMA", defaultSchema(defaultApplicationSchema)),
          McpServer.Config.fromEnvironment(env)
      );
    }

  }

  /// Runs the command of the arguments, `serve` or `migrate`. Exits the process if serving fails to start.
  ///
  /// @param service                  the name of the application, e.g. `Hello world`
  /// @param defaultApplicationSchema the application's default schema, e.g. `hello_world`, after which the MCP
  ///                                 server's is named
  /// @param applicationInbox         the HTTP inbox of the application, whose requests with a description are tools
  public static void run(
      String service,
      String defaultApplicationSchema,
      HttpInbox applicationInbox,
      String[] args,
      Map<String, String> env
  ) {
    long t0 = System.nanoTime();
    String command = args.length == 0 ? "serve" : args[0];
    switch (command) {
      case "serve" -> {
        HttpServer.Listening server;
        StateMachine stateMachine;
        McpServer mcpServer;
        try {
          Config config = Config.fromEnvironment(env, defaultApplicationSchema);
          DataSource dataSource = new DataSourceBuilder(Database.named(config.database()), config.databaseConfig()).buildPooled();
          mcpServer = new McpServer(service, config.server(), applicationInbox.requests());
          stateMachine = stateMachine(config, dataSource, mcpServer);
          server = serve(config, stateMachine, mcpServer);
        } catch (RuntimeException e) {
          // The workers of the state machine would keep the process running without serving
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
      case "migrate" -> Migration.run(env, defaultSchema(defaultApplicationSchema));
      default -> {
        System.err.println("Usage: mcp [serve|migrate]");
        System.exit(2);
      }
    }
  }

  /// Creates the MCP server's schema if it does not exist, and fails if it exists with a different structure, as
  /// `migrate` does, but throws if it fails
  ///
  /// @param defaultApplicationSchema the application's default schema, e.g. `hello_world`
  public static void migrate(Map<String, String> env, String defaultApplicationSchema) {
    Migration.migrate(env, defaultSchema(defaultApplicationSchema));
  }

  /// The MCP server's default schema
  private static String defaultSchema(String applicationSchema) {
    return applicationSchema + "_mcp";
  }

  /// The MCP server's own state machine, in the MCP server's schema
  public static StateMachine stateMachine(Config config, DataSource dataSource, McpServer mcpServer) {
    return new StateMachine(
        null,
        mcpServer.inbox().entityTypes(),
        dataSource,
        null, // The schema is created by the migrate admin process
        config.schema(),
        null,
        Clock.systemUTC(),
        // Writes the events to stdout for monitoring, e.g. the requests the application couldn't be reached for
        new JsonLinesListener()
    );
  }

  /// Serves the MCP server: every request goes to the inbox of its state machine. A request may wait for the
  /// application as long as the tool timeout, and a few seconds more for the MCP server to answer it.
  public static HttpServer.Listening serve(Config config, StateMachine stateMachine, McpServer mcpServer) {
    return new NettyHttpServer(stateMachine, mcpServer.inbox(), responseTimeout(config.server()))
        .listen(config.port());
  }

  /// The response timeout of the MCP server's listener, longer than the tool timeout, as the timeout of a request not
  /// stored must be at least a second shorter than the response timeout
  static Duration responseTimeout(McpServer.Config config) {
    return config.toolTimeout().plusSeconds(5);
  }

}
