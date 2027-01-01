package com.github.thxmasj.backend.helloworld.mcp;

import com.github.thxmasj.backend.helloworld.api.Api;
import com.github.thxmasj.backend.mcp.McpServerApp;

/// The MCP server of the hello world, an application of its own which serves the requests of the hello world's API as
/// tools to agents, and sends their calls to the hello world at `APPLICATION_URL`. It serves the MCP server on `$PORT`
/// until terminated. It isn't a protected resource, as the hello world's requests need no access token, so it stores
/// nothing and needs no database. See [McpServerApp].
public final class HelloWorldMcp {

  private HelloWorldMcp() {}

  public static void main(String[] args) {
    McpServerApp.run("Hello world", Api.Inbox, args, System.getenv());
  }

}
