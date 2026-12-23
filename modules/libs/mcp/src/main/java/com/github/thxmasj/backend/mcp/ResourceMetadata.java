package com.github.thxmasj.backend.mcp;

import java.util.Collection;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/// The MCP server as an OAuth 2.0 protected resource, as the authorization of MCP describes it: the metadata of RFC 9728,
/// by which an MCP client finds the authorization servers to get a token from, and the challenges pointing to it.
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
    var servers = metadata.putArray("authorization_servers");
    resource.authorizationServers().forEach(server -> servers.add(server.toString()));
    if (!scopes.isEmpty()) {
      var supported = metadata.putArray("scopes_supported");
      scopes.forEach(supported::add);
    }
    // The tokens are bearer tokens in the Authorization header, as the MCP server passes the header on
    metadata.putArray("bearer_methods_supported").add("header");
    metadata.put("resource_name", service + " MCP server");
    return metadata;
  }

  /// The challenge of a request without an access token, pointing to the metadata (RFC 9728 section 5.1)
  static String challenge(McpServer.ProtectedResource resource) {
    return "Bearer " + parameter(resource);
  }

  /// The challenge of the application with the metadata in its `Bearer` challenge, so that the client finds the
  /// authorization servers to get a token, or one with more scope, from. A challenge which doesn't start with a `Bearer`
  /// challenge, as those of the authorizers of access tokens of the application do, is kept as it is, as the MCP server
  /// passes bearer tokens only.
  static String withMetadata(String challenge, McpServer.ProtectedResource resource) {
    String scheme = "Bearer";
    if (!challenge.regionMatches(true, 0, scheme, 0, scheme.length()))
      return challenge;
    String rest = challenge.substring(scheme.length());
    if (rest.isBlank())
      return scheme + " " + parameter(resource);
    // The parameters of the challenge follow after a space, and another challenge after a comma, which a challenge
    // without parameters is followed by at once
    if (rest.startsWith(","))
      return scheme + " " + parameter(resource) + rest;
    if (rest.startsWith(" "))
      return scheme + " " + parameter(resource) + (rest.stripLeading().startsWith(",") ? "" : ",") + rest;
    // Another scheme, e.g. BearerX
    return challenge;
  }

  private static String parameter(McpServer.ProtectedResource resource) {
    return "resource_metadata=\"" + resource.metadataUrl() + "\"";
  }

}
