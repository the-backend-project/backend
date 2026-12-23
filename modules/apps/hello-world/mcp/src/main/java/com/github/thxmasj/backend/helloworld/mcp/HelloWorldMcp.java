package com.github.thxmasj.backend.helloworld.mcp;

import com.github.thxmasj.backend.helloworld.api.Api;
import com.github.thxmasj.backend.mcp.McpServerApp;

/// The MCP server of the hello world, an application of its own which serves the requests of the hello world's API as
/// tools to agents, and sends their calls to the hello world at `APPLICATION_URL`. See [McpServerApp].
///
/// Usage:
///
/// - `hello-world-mcp` serves the MCP server on `$PORT` until terminated.
/// - `hello-world-mcp migrate` creates the MCP server's schema, and exits. Run it as a one-off admin process before
/// serving.
public final class HelloWorldMcp {

  private HelloWorldMcp() {}

  public static void main(String[] args) {
    McpServerApp.run("Hello world", "hello_world", Api.Inbox, args, System.getenv());
  }

}
