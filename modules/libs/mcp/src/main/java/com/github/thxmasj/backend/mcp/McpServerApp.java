package com.github.thxmasj.backend.mcp;

import com.github.thxmasj.backend.core.JsonLinesListener;
import com.github.thxmasj.backend.core.StateMachine;
import com.github.thxmasj.backend.http.inbox.HttpInbox;
import com.github.thxmasj.backend.http.inbox.HttpServer;
import com.github.thxmasj.backend.http.inbox.NettyHttpServer;
import java.time.Duration;
import java.util.Map;

/// Runs the MCP server of an application as an application of its own, following the conventions of the apps: it is
/// configured by environment variables, and serves HTTP on `$PORT` until terminated. It stores nothing, so it needs no
/// database, and has no migrate admin process.
///
/// An application's MCP server is a module of its own, depending on the module of the application's API for its inbox
/// requests, whose main method is one line:
///
/// ```java
/// public static void main(String[] args) {
///   McpServerApp.run("Orders", Api.Inbox, System.getenv());
/// }
/// ```
///
/// It serves the MCP server at `/mcp`, and sends the requests of the tool calls to the application at
/// `APPLICATION_URL`, with tokens exchanged at `MCP_TOKEN_ENDPOINT` if it is a protected resource (see
/// [McpServer.ProtectedResource]).
public final class McpServerApp {

  private McpServerApp() {}

  /// What the MCP server app is configured to serve with, by environment variables (12-factor III)
  ///
  /// @param server where the application is, who may call the tools, and how the tool calls are authorized
  public record Config(int port, McpServer.Config server) {

    public static Config fromEnvironment(Map<String, String> env) {
      return new Config(Integer.parseInt(env.getOrDefault("PORT", "8080")), McpServer.Config.fromEnvironment(env));
    }

  }

  /// Serves the MCP server until the process is terminated. Exits the process if serving fails to start.
  ///
  /// @param service          the name of the application, e.g. `Hello world`
  /// @param applicationInbox the HTTP inbox of the application, whose requests with a description are tools
  public static void run(String service, HttpInbox applicationInbox, Map<String, String> env) {
    long t0 = System.nanoTime();
    HttpServer.Listening server;
    StateMachine stateMachine;
    McpServer mcpServer;
    try {
      Config config = Config.fromEnvironment(env);
      mcpServer = new McpServer(service, config.server(), applicationInbox.requests());
      stateMachine = stateMachine(mcpServer);
      server = serve(config, stateMachine, mcpServer);
    } catch (RuntimeException e) {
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

  /// The MCP server's own state machine, without a database, as it stores nothing
  public static StateMachine stateMachine(McpServer mcpServer) {
    return StateMachine.builder(mcpServer.inbox().entityTypes())
        // Writes the events to stdout for monitoring, e.g. the requests the application couldn't be reached for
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
