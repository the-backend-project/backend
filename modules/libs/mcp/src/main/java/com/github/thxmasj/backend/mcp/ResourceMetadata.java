package com.github.thxmasj.backend.mcp;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/// The MCP server as an OAuth 2.0 protected resource, as the authorization of MCP describes it: the metadata of RFC 9728,
/// by which an MCP client finds the authorization server to get a token from, and the challenges pointing to it.
final class ResourceMetadata {

  /// The well-known path of the metadata (RFC 9728 section 3), after which the path of the resource identifier may
  /// follow
  static final String Path = "/.well-known/oauth-protected-resource";

  private static final JsonNodeFactory nodes = JsonNodeFactory.instance;

  private ResourceMetadata() {}

  /// Whether the metadata is requested at the path. It is served at the well-known path, with any path after it, as the
  /// server is one resource, and a proxy in front may serve it under a path of its own. A client checks that the
  /// `resource` of the metadata is the identifier it asked for (RFC 9728 section 3.3).
  static boolean isPath(String path) {
    return path.equals(Path) || path.startsWith(Path + "/");
  }

  /// The metadata of the resource (RFC 9728 section 2)
  ///
  /// @param service the name of the application, after which the resource is named
  /// @param scopes  the scopes the tools require, of which the client may ask for those it needs
  static ObjectNode of(McpServer.ProtectedResource resource, String service, Collection<String> scopes) {
    ObjectNode metadata = nodes.objectNode().put("resource", resource.resource().toString());
    metadata.putArray("authorization_servers").add(resource.authorizationServer().toString());
    if (!scopes.isEmpty()) {
      var supported = metadata.putArray("scopes_supported");
      scopes.forEach(supported::add);
    }
    // The tokens are bearer tokens in the Authorization header, as the authorization of MCP requires
    metadata.putArray("bearer_methods_supported").add("header");
    metadata.put("resource_name", service + " MCP server");
    return metadata;
  }

  /// The `Bearer` challenge of a `WWW-Authenticate` value with the metadata (RFC 9728 section 5.1), so that the client
  /// finds the authorization server to get a token, or one with more scope, from, or the value as it is if it has no
  /// `Bearer` challenge. See [BearerChallenge#withMetadata].
  static String withMetadata(String challenge, McpServer.ProtectedResource resource) {
    return BearerChallenge.of(challenge).map(c -> c.withMetadata(resource)).orElse(challenge);
  }

  /// The `Bearer` challenge of a `WWW-Authenticate` value, wherever it is among its challenges (RFC 9110 section 11.6.1)
  ///
  /// @param parameters the parameters of the challenge, e.g. `error="insufficient_scope"`, as they are written
  record BearerChallenge(List<String> parameters) {

    private static final Pattern parameter = Pattern.compile("(?s)^([!#$%&'*+.^_`|~0-9A-Za-z-]+)\\s*=\\s*(.*)$");
    private static final Pattern scheme = Pattern.compile("(?s)^([!#$%&'*+.^_`|~0-9A-Za-z-]+)(?:\\s+(.*))?$");

    BearerChallenge {
      parameters = List.copyOf(parameters);
    }

    /// The `Bearer` challenge of the value, or empty if it has none
    static Optional<BearerChallenge> of(String value) {
      List<String> bearer = null;
      boolean inBearer = false;
      for (String element : elements(value)) {
        if (element.isEmpty())
          continue;
        // A parameter of the challenge before it, or the scheme of another challenge, with its first parameter or
        // token68, if it has one
        if (parameter.matcher(element).matches()) {
          if (inBearer)
            bearer.add(element);
          continue;
        }
        Matcher challenge = scheme.matcher(element);
        if (!challenge.matches()) {
          inBearer = false;
          continue;
        }
        inBearer = bearer == null && challenge.group(1).equalsIgnoreCase("Bearer");
        if (inBearer) {
          bearer = new ArrayList<>();
          if (challenge.group(2) != null && !challenge.group(2).isBlank())
            bearer.add(challenge.group(2).strip());
        }
      }
      return Optional.ofNullable(bearer).map(BearerChallenge::new);
    }

    /// The value of the parameter, unquoted, the name case-insensitive, or empty if the challenge has none
    Optional<String> parameter(String name) {
      for (String p : parameters) {
        Matcher m = parameter.matcher(p);
        if (m.matches() && m.group(1).equalsIgnoreCase(name))
          return Optional.of(unquoted(m.group(2).strip()));
      }
      return Optional.empty();
    }

    /// The scopes of the `scope` parameter, or none if it has none
    List<String> scopes() {
      return parameter("scope").stream().flatMap(s -> Arrays.stream(s.trim().split(" +"))).filter(s -> !s.isEmpty()).toList();
    }

    /// The challenge with the `scope` parameter naming the scopes, in place of any it has
    BearerChallenge withScopes(List<String> scopes) {
      var replaced = new ArrayList<String>();
      for (String p : parameters) {
        Matcher m = parameter.matcher(p);
        if (!m.matches() || !m.group(1).equalsIgnoreCase("scope"))
          replaced.add(p);
      }
      replaced.add("scope=\"" + String.join(" ", scopes) + "\"");
      return new BearerChallenge(replaced);
    }

    /// The challenge with the metadata. A challenge of another scheme, e.g. `DPoP`, is left out, as the MCP server
    /// accepts bearer tokens only. A `resource_metadata` the challenge has already, e.g. of an application which is a
    /// protected resource of its own, is replaced, as the client gets its tokens for the MCP server, not the
    /// application.
    String withMetadata(McpServer.ProtectedResource resource) {
      var result = new StringBuilder("Bearer resource_metadata=\"").append(resource.metadataUrl()).append('"');
      for (String p : parameters) {
        Matcher m = parameter.matcher(p);
        if (!m.matches() || !m.group(1).equalsIgnoreCase("resource_metadata"))
          result.append(", ").append(p);
      }
      return result.toString();
    }

    /// The elements of the value between its commas, outside of quoted strings, stripped
    private static List<String> elements(String value) {
      var elements = new ArrayList<String>();
      var element = new StringBuilder();
      boolean quoted = false;
      for (int i = 0; i < value.length(); i++) {
        char c = value.charAt(i);
        if (quoted && c == '\\' && i + 1 < value.length()) {
          element.append(c).append(value.charAt(++i));
          continue;
        }
        if (c == '"')
          quoted = !quoted;
        if (c == ',' && !quoted) {
          elements.add(element.toString().strip());
          element.setLength(0);
        } else {
          element.append(c);
        }
      }
      elements.add(element.toString().strip());
      return elements;
    }

    private static String unquoted(String value) {
      if (value.length() < 2 || !value.startsWith("\"") || !value.endsWith("\""))
        return value;
      return value.substring(1, value.length() - 1).replaceAll("\\\\(.)", "$1");
    }

  }

}
