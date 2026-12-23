package com.github.thxmasj.backend.helloworld.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.thxmasj.backend.core.Migration;
import com.github.thxmasj.backend.core.StateMachine;
import com.github.thxmasj.backend.core.database.DataSourceBuilder;
import com.github.thxmasj.backend.core.database.Database;
import com.github.thxmasj.backend.helloworld.api.Api;
import com.github.thxmasj.backend.helloworld.api.Config;
import com.github.thxmasj.backend.helloworld.api.HelloWorld;
import com.github.thxmasj.backend.http.inbox.HttpServer.Listening;
import com.github.thxmasj.backend.mcp.McpServer;
import com.github.thxmasj.backend.mcp.McpServerApp;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/// Runs the hello world and its MCP server against the test database the way they are deployed: each migrated as admin
/// into a schema of its own, and served as an ordinary login, the MCP server calling the hello world over HTTP
public class HelloWorldMcpTest {

  private static final JsonMapper mapper = JsonMapper.builder().build();
  private static final String applicationSchema = UUID.randomUUID().toString();
  private static final String schema = UUID.randomUUID().toString();
  private static StateMachine applicationStateMachine;
  private static Listening application;
  private static StateMachine stateMachine;
  private static Listening server;
  private static final HttpClient http = HttpClient.newHttpClient();

  @BeforeAll
  public static void setUp() {
    var applicationEnv = env("testadmin", "Please_hide_me_too!");
    applicationEnv.put("DATABASE_SCHEMA", applicationSchema);
    Migration.migrate(applicationEnv, Config.DefaultSchema);
    applicationEnv.putAll(env("testlogin", "Please_hide_me!"));
    applicationEnv.put("DATABASE_SCHEMA", applicationSchema);
    Config applicationConfig = Config.fromEnvironment(applicationEnv);
    applicationStateMachine = HelloWorld.stateMachine(applicationConfig);
    application = HelloWorld.serve(applicationStateMachine, applicationConfig.port());

    McpServerApp.migrate(env("testadmin", "Please_hide_me_too!"), "hello_world");
    var config = McpServerApp.Config.fromEnvironment(env("testlogin", "Please_hide_me!"), "hello_world");
    DataSource dataSource = new DataSourceBuilder(Database.named(config.database()), config.databaseConfig()).buildPooled();
    var mcpServer = new McpServer("Hello world", config.server(), Api.Inbox.requests());
    stateMachine = McpServerApp.stateMachine(config, dataSource, mcpServer);
    server = McpServerApp.serve(config, stateMachine, mcpServer);
  }

  @AfterAll
  public static void tearDown() throws Exception {
    server.close();
    stateMachine.close();
    application.close();
    applicationStateMachine.close();
  }

  private static Map<String, String> env(String user, String password) {
    var env = new HashMap<String, String>();
    env.put("PORT", "0");
    env.put("DATABASE_HOST", "localhost");
    env.put("DATABASE_PORT", "11433");
    env.put("DATABASE_NAME", "work");
    env.put("DATABASE_USER", user);
    env.put("DATABASE_PASSWORD", password);
    env.put("DATABASE_TRUST_SERVER_CERTIFICATE", "true");
    env.put("DATABASE_SCHEMA", schema);
    env.put("DATABASE_ROLE", "Test");
    env.put("APPLICATION_URL", application != null ? "http://localhost:" + application.port() : "http://localhost:9");
    return env;
  }

  @Test
  public void servesTheRequestsOfTheApiAsTools() throws Exception {
    JsonNode tools = rpc("tools/list", "{}").path("result").path("tools");
    assertThat(tools).hasSize(1);
    assertThat(tools.path(0).path("name").asString()).isEqualTo("GreetingRequest");
    assertThat(tools.path(0).path("annotations").path("readOnlyHint").asBoolean()).isTrue();
  }

  @Test
  public void callsTheApi() throws Exception {
    JsonNode response = rpc("tools/call", "{\"name\": \"GreetingRequest\", \"arguments\": {}}");
    JsonNode result = response.path("result");
    assertThat(result.path("isError").asBoolean()).as(response.toString()).isFalse();
    assertThat(result.path("content").path(0).path("text").asString()).as(response.toString()).contains("<h1>Hello, world!</h1>");
  }

  @Test
  public void whenHealthRequestedThenOk() throws Exception {
    var response = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + server.port() + "/health")).GET().build(), BodyHandlers.ofString());
    assertThat(response.statusCode()).isEqualTo(200);
  }

  @Test
  public void whenMigratedAgainThenSchemaIsVerified() {
    // The migration of the MCP server can be run again, as with every deploy
    McpServerApp.migrate(env("testadmin", "Please_hide_me_too!"), "hello_world");
  }

  private static JsonNode rpc(String method, String params) throws Exception {
    var request = HttpRequest.newBuilder(URI.create("http://localhost:" + server.port() + "/mcp"))
        .header("Content-Type", "application/json")
        .header("Accept", "application/json, text/event-stream")
        .POST(BodyPublishers.ofString("{\"jsonrpc\": \"2.0\", \"id\": 1, \"method\": \"" + method + "\", \"params\": " + params + "}"))
        .build();
    return mapper.readTree(http.send(request, BodyHandlers.ofString()).body());
  }

}
