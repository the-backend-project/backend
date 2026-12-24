package com.github.thxmasj.backend.http.inbox;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

public class ResourcesTest {

  @Test
  public void whenNormalizedThenSchemeAndHostAreLowerCaseAndDefaultPortAndTrailingSlashesAreDropped() {
    assertThat(Resources.normalized("HTTPS://MCP.Example.com:443/mcp/")).isEqualTo("https://mcp.example.com/mcp");
    assertThat(Resources.normalized("https://mcp.example.com/")).isEqualTo("https://mcp.example.com");
    assertThat(Resources.normalized("https://mcp.example.com//")).isEqualTo("https://mcp.example.com");
    assertThat(Resources.normalized("http://localhost:80/Path/A?q=B")).isEqualTo("http://localhost/Path/A?q=B");
    assertThat(Resources.normalized("https://mcp.example.com:8443/mcp")).isEqualTo("https://mcp.example.com:8443/mcp");
    assertThat(Resources.normalized("http://mcp.example.com:443/mcp")).isEqualTo("http://mcp.example.com:443/mcp");
    assertThat(Resources.normalized("https://mcp.example.com/mcp?")).isEqualTo("https://mcp.example.com/mcp");
    assertThat(Resources.normalized("URN:Example:Resource")).isEqualTo("urn:Example:Resource");
  }

  @Test
  public void whenPortHasLeadingZerosOrIsEmptyThenItIsReadAsANumber() {
    assertThat(Resources.normalized("https://mcp.example.com:0443/mcp")).isEqualTo("https://mcp.example.com/mcp");
    assertThat(Resources.normalized("http://mcp.example.com:080/mcp")).isEqualTo("http://mcp.example.com/mcp");
    assertThat(Resources.normalized("https://mcp.example.com:08443/mcp")).isEqualTo("https://mcp.example.com:8443/mcp");
    assertThat(Resources.normalized("https://mcp.example.com:0/mcp")).isEqualTo("https://mcp.example.com:0/mcp");
    assertThat(Resources.normalized("https://mcp.example.com:/mcp")).isEqualTo("https://mcp.example.com/mcp");
  }

  @Test
  public void whenHostIsNoHostNameForUriThenItIsNormalizedToo() {
    assertThat(Resources.normalized("HTTP://Orders_API:80/mcp/")).isEqualTo("http://orders_api/mcp");
    assertThat(Resources.normalized("http://User@Orders_API:8080/mcp")).isEqualTo("http://User@orders_api:8080/mcp");
    assertThat(Resources.normalized("https://[::1]:443/mcp")).isEqualTo("https://[::1]/mcp");
    assertThat(Resources.normalized("https://[::1]:8443/mcp")).isEqualTo("https://[::1]:8443/mcp");
    assertThat(Resources.normalized("https://[::1]:0443/mcp")).isEqualTo("https://[::1]/mcp");
  }

  @Test
  public void whenNotAResourceThenItIsAsItIs() {
    assertThat(Resources.normalized("Payments-API")).isEqualTo("Payments-API");
    assertThat(Resources.normalized("/relative/")).isEqualTo("/relative/");
    assertThat(Resources.normalized("https://mcp.example.com/#Fragment")).isEqualTo("https://mcp.example.com/#Fragment");
    assertThat(Resources.normalized("not a URI")).isEqualTo("not a URI");
    assertThat(Resources.normalized(null)).isNull();
  }

}
