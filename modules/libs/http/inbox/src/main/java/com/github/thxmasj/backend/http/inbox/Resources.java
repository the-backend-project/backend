package com.github.thxmasj.backend.http.inbox;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;

/// Resources of [RFC 8707](https://www.rfc-editor.org/rfc/rfc8707), the absolute URIs naming what an access token is
/// for, as its `aud`
public final class Resources {

  private Resources() {}

  /// The normalized form of a resource, so that two ways of writing the same resource are equal, as the
  /// [identity provider](https://github.com/the-backend-project/identity-provider) puts it in the `aud` of its tokens.
  /// The scheme and the host are lower case, as they don't tell URIs apart, RFC 3986 section 6.2.2.1, and a default
  /// port, 80 for `http` and 443 for `https`, is dropped, as is an empty one, RFC 3986 section 6.2.3. A port is read as
  /// a number, so `:0443` is the default port too, and `:08443` is `:8443`. Trailing slashes of the path are dropped,
  /// as the MCP authorization spec asks of the canonical URI of a server, and so is an empty query, which RFC 3986
  /// section 6.2.3 says is the same as none. The path, the query, the user info and an opaque URI are otherwise as
  /// given.
  ///
  /// A value which is not a resource, an absolute URI without a fragment, e.g. a client id such as `payments-api`, is
  /// as it is.
  ///
  /// @param value the resource, or null
  /// @return the normalized resource, or the value as it is if it is not a resource
  public static String normalized(String value) {
    if (value == null)
      return null;
    URI uri;
    try {
      uri = new URI(value);
    } catch (URISyntaxException e) {
      return value;
    }
    if (!uri.isAbsolute() || uri.getRawFragment() != null)
      return value;
    String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
    if (uri.isOpaque())
      return scheme + ":" + uri.getRawSchemeSpecificPart();
    String path = uri.getRawPath() != null ? uri.getRawPath() : "";
    while (path.endsWith("/"))
      path = path.substring(0, path.length() - 1);
    return scheme + ":"
        + (uri.getRawAuthority() != null ? "//" + normalizedAuthority(scheme, uri.getRawAuthority()) : "")
        + path
        + (uri.getRawQuery() != null && !uri.getRawQuery().isEmpty() ? "?" + uri.getRawQuery() : "");
  }

  /// The authority with its host in lower case and without a default port. It is taken apart here, not by [URI], which
  /// has no host for a name it doesn't take for a host name, e.g. one with an underscore, as many names of services in
  /// Docker have.
  private static String normalizedAuthority(String scheme, String authority) {
    int at = authority.lastIndexOf('@');
    String userInfo = authority.substring(0, at + 1);
    String host = authority.substring(at + 1);
    String port = "";
    // The colon of a port, not one of an IPv6 address in brackets
    int colon = host.lastIndexOf(':');
    if (colon > host.lastIndexOf(']')) {
      port = host.substring(colon + 1);
      host = host.substring(0, colon);
    }
    return userInfo + host.toLowerCase(Locale.ROOT) + normalizedPort(scheme, port);
  }

  /// The port as a number after a colon, or nothing for the default port of the scheme or an empty port. A port which
  /// is not a number is as it is.
  private static String normalizedPort(String scheme, String port) {
    if (port.isEmpty())
      return "";
    if (!port.chars().allMatch(c -> c >= '0' && c <= '9'))
      return ":" + port;
    String number = port.replaceFirst("^0+(?=.)", "");
    boolean defaultPort = number.equals("443") && scheme.equals("https") || number.equals("80") && scheme.equals("http");
    return defaultPort ? "" : ":" + number;
  }

}
