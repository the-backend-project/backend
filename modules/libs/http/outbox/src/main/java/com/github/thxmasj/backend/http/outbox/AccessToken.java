package com.github.thxmasj.backend.http.outbox;

import java.time.Clock;
import java.time.Instant;
import java.util.regex.Pattern;

/// An access token, when it expires, and whether it is bound to a key of the client by DPoP
final class AccessToken {

  private final String token;
  private final Instant expiry;
  private final boolean dpop;

  AccessToken(String token, long expiresIn, boolean dpop, Clock clock) {
    this.token = token;
    this.expiry = clock.instant().plusSeconds(expiresIn);
    this.dpop = dpop;
  }

  static AccessToken parse(String input, Clock clock) {
    return Parser.parse(input, clock);
  }


  String token() {
    return token;
  }

  Instant expiry() {
    return expiry;
  }

  /// Whether the `token_type` is `DPoP`, RFC 9449 section 5, so that the token is sent with a proof. Any other type,
  /// or none, is taken as `Bearer`, e.g. one a token endpoint which ignored the proof gave.
  boolean dpop() {
    return dpop;
  }

  private static class Parser {

    private static final Pattern tokenPattern = Pattern.compile("\"access_token\"\\s*:\\s*\"(.+?)\"");
    private static final Pattern expiryPattern = Pattern.compile("\"expires_in\"\\s*:\\s*(\\d+)");
    private static final Pattern typePattern = Pattern.compile("\"token_type\"\\s*:\\s*\"(.+?)\"");

    static AccessToken parse(String input, Clock clock) {
      var tokenMatcher = tokenPattern.matcher(input);
      var expiryMatcher = expiryPattern.matcher(input);
      if (!tokenMatcher.find()) {
        throw new IllegalArgumentException("No access_token attribute found in " + input);
      }
      if (!expiryMatcher.find()) {
        throw new IllegalArgumentException("No expires_in attribute found in " + input);
      }
      var typeMatcher = typePattern.matcher(input);
      // The token type is case-insensitive, RFC 6749 section 5.1
      boolean dpop = typeMatcher.find() && typeMatcher.group(1).equalsIgnoreCase("DPoP");
      return new AccessToken(tokenMatcher.group(1), Long.parseLong(expiryMatcher.group(1)), dpop, clock);
    }
  }

}
