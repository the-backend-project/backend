package com.github.thxmasj.backend.mcp;

import java.util.Collection;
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

  /// The challenge with the metadata in its `Bearer` challenge (RFC 9728 section 5.1), so that the client finds the
  /// authorization server to get a token, or one with more scope, from. A challenge which doesn't start with a `Bearer`
  /// challenge, as those of the authorizers of access tokens do, is kept as it is, as the MCP server accepts bearer
  /// tokens only. A `resource_metadata` the challenge has already, e.g. of an application which is a protected resource
  /// of its own, is replaced, as the client gets its tokens for the MCP server, not the application.
  static String withMetadata(String challenge, McpServer.ProtectedResource resource) {
    String scheme = "Bearer";
    if (!challenge.regionMatches(true, 0, scheme, 0, scheme.length()))
      return challenge;
    var existing = existingParameter.matcher(challenge);
    if (existing.find())
      return existing.replaceAll(java.util.regex.Matcher.quoteReplacement(parameter(resource)));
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

  /// A `resource_metadata` parameter, of a quoted string or a token, the name case-insensitive (RFC 9110 section 11.2)
  private static final java.util.regex.Pattern existingParameter =
      java.util.regex.Pattern.compile("(?i)(?<=[\\s,])resource_metadata\\s*=\\s*(\"(?:[^\"\\\\]|\\\\.)*\"|[^\\s,]*)");

  private static String parameter(McpServer.ProtectedResource resource) {
    return "resource_metadata=\"" + resource.metadataUrl() + "\"";
  }

}
