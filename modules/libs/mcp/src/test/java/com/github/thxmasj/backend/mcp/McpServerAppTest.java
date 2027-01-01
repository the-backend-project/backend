package com.github.thxmasj.backend.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

public class McpServerAppTest {

  private static Map<String, String> protectedResource() {
    var env = new HashMap<String, String>();
    env.put("APPLICATION_URL", "https://orders.example.com");
    env.put("MCP_RESOURCE", "https://mcp.orders.example.com/mcp");
    env.put("MCP_AUTHORIZATION_SERVER", "https://idp.example.com");
    env.put("MCP_JWKS_URI", "https://idp.example.com/.well-known/jwks.json");
    env.put("MCP_TOKEN_ENDPOINT", "https://idp.example.com/token");
    env.put("MCP_CLIENT_ID", "orders-mcp");
    env.put("MCP_CLIENT_SECRET", "secret");
    env.put("MCP_APPLICATION_AUDIENCE", "https://orders.example.com");
    return env;
  }

  private static Map<String, String> withDatabase(Map<String, String> env) {
    env.put("DATABASE_HOST", "database");
    env.put("DATABASE_NAME", "orders");
    env.put("DATABASE_USER", "orders_mcp");
    env.put("DATABASE_PASSWORD", "password");
    return env;
  }

  @Test
  public void aProtectedResourceStoresInTheSchemaMcpByDefault() {
    var config = McpServerApp.Config.fromEnvironment(withDatabase(protectedResource()));
    assertThat(config.storage()).isPresent();
    assertThat(config.storage().get().database()).isEqualTo("mssql");
    assertThat(config.storage().get().schema()).isEqualTo("mcp");
    assertThat(config.storage().get().databaseConfig().host()).isEqualTo("database");
  }

  @Test
  public void aProtectedResourceTakesTheSchemaOfTheEnvironment() {
    var env = withDatabase(protectedResource());
    env.put("DATABASE_SCHEMA", "orders_mcp");
    assertThat(McpServerApp.Config.fromEnvironment(env).storage().orElseThrow().schema()).isEqualTo("orders_mcp");
  }

  @Test
  public void aProtectedResourceRequiresADatabase() {
    assertThatThrownBy(() -> McpServerApp.Config.fromEnvironment(protectedResource()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("DATABASE_");
  }

  @Test
  public void anMcpServerWhichIsntAProtectedResourceStoresNothing() {
    var config = McpServerApp.Config.fromEnvironment(Map.of("APPLICATION_URL", "http://localhost:8080"));
    assertThat(config.storage()).isEmpty();
  }

}
