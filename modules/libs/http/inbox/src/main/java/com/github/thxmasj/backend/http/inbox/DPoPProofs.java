package com.github.thxmasj.backend.http.inbox;

import static java.nio.charset.StandardCharsets.US_ASCII;

import com.github.thxmasj.backend.core.Validated;
import com.github.thxmasj.backend.http.HttpRequest;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSVerifier;
import com.nimbusds.jose.crypto.ECDSAVerifier;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.util.Base64URL;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.net.URI;
import java.net.URISyntaxException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.ParseException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;

/// The DPoP proofs of RFC 9449, with which a client proves that it holds the private key an access token is bound to:
/// JWTs signed with the key, which is in their header, for one request. A proof is valid if it
///
/// - has the `typ` `dpop+jwt`, an algorithm of [#algorithms], and a public key in its `jwk` header which signed it: an
///   RSA key of 2048 to 4096 bits with a public exponent of at most 32 bits, or an EC key of the curve P-256;
/// - is for the request: its `htm` is the method, and its `htu` the URL the client called, compared without query and
///   fragment. The URL is the base URL of the server, e.g. `https://api.example.com`, with the path of the request, so
///   it is the same behind a proxy, which may give the server another host or scheme;
/// - is issued within [#maxAge] before now, give or take [#clockSkew];
/// - has a `jti` of at most [#maxJtiLength] characters;
/// - has the `ath`, the hash of the access token, if it is sent with one.
///
/// The `jti` is not checked here: the caller claims it, so that a proof is used once, e.g. by
/// [com.github.thxmasj.backend.transport.inbox.Authorization#authorizedOnce]. Server-provided nonces, section 8, are
/// not supported, so a proof with a `nonce` is accepted, and the nonce ignored.
public final class DPoPProofs {

  /// The `typ` of a DPoP proof, RFC 9449 section 4.2
  static final String Type = "dpop+jwt";
  /// The algorithms a proof may be signed with, as `dpop_signing_alg_values_supported` and the `algs` of a challenge
  public static final List<String> algorithms = List.of("RS256", "PS256", "ES256");
  /// How long after it is issued a proof is accepted. A proof can be used once, so the limit only bounds how long one
  /// made ahead of time, e.g. by an attacker running code on the client for a moment, can be used.
  public static final Duration maxAge = Duration.ofSeconds(60);
  /// The difference between the clocks of the client and the server that is accepted
  public static final Duration clockSkew = Duration.ofSeconds(10);
  /// The longest `jti` accepted, which is stored in the event log
  public static final int maxJtiLength = 200;
  /// The sizes of the moduli of RSA keys, of which the largest bounds the time verifying a signature takes
  private static final int minModulusBits = 2048, maxModulusBits = 4096;
  /// The largest public exponent of an RSA key, as verifying a signature with a large one takes as long as signing
  private static final int maxExponentBits = 32;

  private final URI baseUrl;
  private final Clock clock;

  /// A verified proof
  ///
  /// @param jkt the JWK SHA-256 thumbprint of its key, RFC 7638, which an access token bound to the key has as its
  ///            `cnf.jkt`
  /// @param jti its `jti`, which may be used once with the key
  public record Proof(String jkt, String jti) {

    /// The id of the proof among those of every key, its `jti` with the thumbprint of its key, as the `jti`s of
    /// different keys may be the same
    public String id() {
      return jkt + " " + jti;
    }
  }

  /// @param baseUrl the URL the clients call the server at, e.g. `https://api.example.com`, which the `htu` of a
  ///                proof is with the path of the request. A path of its own, e.g. of a proxy in front, comes before
  ///                that of the request.
  /// @throws IllegalArgumentException if the base URL is not an absolute http or https URL without query and fragment
  public DPoPProofs(URI baseUrl, Clock clock) {
    if (baseUrl == null || baseUrl.getHost() == null || !List.of("http", "https").contains(baseUrl.getScheme())
        || baseUrl.getRawQuery() != null || baseUrl.getRawFragment() != null)
      throw new IllegalArgumentException("The base URL of DPoP proofs must be an absolute http or https URL without query and fragment: " + baseUrl);
    this.baseUrl = baseUrl;
    this.clock = clock;
  }

  /// The proof of the request, verified for its method and URL, and for the access token if it is sent with one
  ///
  /// @param proof       the value of the `DPoP` header
  /// @param accessToken the access token of the request, whose hash is the `ath` of the proof, or null for a request
  ///                    without one, e.g. to a token endpoint
  /// @return the proof, or why it is invalid
  public Validated<Proof> verify(String proof, HttpRequest<?> request, String accessToken) {
    if (proof == null || proof.isBlank())
      return Validated.invalid("The DPoP proof is missing");
    SignedJWT jwt;
    JWTClaimsSet claims;
    try {
      jwt = SignedJWT.parse(proof.trim());
      claims = jwt.getJWTClaimsSet();
    } catch (ParseException e) {
      return Validated.invalid("The DPoP proof is not a signed JWT");
    }
    var header = jwt.getHeader();
    if (header.getType() == null || !isType(header.getType().getType()))
      return Validated.invalid("The typ of the DPoP proof is not " + Type);
    JWSAlgorithm algorithm = header.getAlgorithm();
    if (algorithm == null || !algorithms.contains(algorithm.getName()))
      return Validated.invalid("The DPoP proof is not signed with one of " + String.join(", ", algorithms));
    JWK key = header.getJWK();
    if (key == null)
      return Validated.invalid("The DPoP proof has no jwk");
    if (key.isPrivate())
      return Validated.invalid("The jwk of the DPoP proof has private parts");
    String invalidKey = invalidKey(key, algorithm);
    if (invalidKey != null)
      return Validated.invalid(invalidKey);
    try {
      if (!jwt.verify(verifier(key)))
        return Validated.invalid("The DPoP proof is not signed by its jwk");
    } catch (JOSEException e) {
      return Validated.invalid("The DPoP proof is not signed by its jwk");
    }
    String htm, htu, ath, jti;
    try {
      htm = claims.getStringClaim("htm");
      htu = claims.getStringClaim("htu");
      ath = claims.getStringClaim("ath");
      jti = claims.getStringClaim("jti");
    } catch (ParseException e) {
      return Validated.invalid("A claim of the DPoP proof is not a string");
    }
    if (!request.method().name().equals(htm))
      return Validated.invalid("The htm of the DPoP proof is not the method of the request");
    if (htu == null || !htu(request).equals(normalized(htu)))
      return Validated.invalid("The htu of the DPoP proof is not the URL of the request");
    // Nimbus gives null for an iat which isn't a time, as for one which is missing
    Instant issuedAt = claims.getIssueTime() != null ? claims.getIssueTime().toInstant() : null;
    Instant now = clock.instant();
    if (issuedAt == null)
      return Validated.invalid("The DPoP proof has no iat");
    if (issuedAt.isAfter(now.plus(clockSkew)))
      return Validated.invalid("The DPoP proof is issued in the future");
    if (issuedAt.isBefore(now.minus(maxAge).minus(clockSkew)))
      return Validated.invalid("The DPoP proof was issued more than " + maxAge.toSeconds() + " seconds ago");
    if (jti == null || jti.isEmpty() || jti.length() > maxJtiLength)
      return Validated.invalid("The jti of the DPoP proof is missing or longer than " + maxJtiLength + " characters");
    if (accessToken != null && !hash(accessToken).equals(ath))
      return Validated.invalid(ath == null ? "The DPoP proof has no ath" : "The ath of the DPoP proof is not the hash of the access token");
    try {
      return Validated.valid(new Proof(key.computeThumbprint("SHA-256").toString(), jti));
    } catch (JOSEException e) {
      return Validated.invalid("The thumbprint of the jwk of the DPoP proof can't be computed");
    }
  }

  /// Why the key may not sign proofs with the algorithm, or null if it may
  private static String invalidKey(JWK key, JWSAlgorithm algorithm) {
    if (key.getAlgorithm() != null && !key.getAlgorithm().equals(algorithm))
      return "The jwk of the DPoP proof is for another algorithm";
    if (key instanceof RSAKey rsa && !algorithm.equals(JWSAlgorithm.ES256)) {
      int modulusBits = rsa.getModulus().decodeToBigInteger().bitLength();
      if (modulusBits < minModulusBits || modulusBits > maxModulusBits)
        return "The RSA key of the DPoP proof is not of " + minModulusBits + " to " + maxModulusBits + " bits";
      if (rsa.getPublicExponent().decodeToBigInteger().bitLength() > maxExponentBits)
        return "The public exponent of the RSA key of the DPoP proof is too large";
      return null;
    }
    if (key instanceof ECKey ec && algorithm.equals(JWSAlgorithm.ES256))
      return Curve.P_256.equals(ec.getCurve()) ? null : "The EC key of the DPoP proof is not of the curve P-256";
    return "The jwk of the DPoP proof is not a key of its algorithm";
  }

  private static JWSVerifier verifier(JWK key) throws JOSEException {
    return key instanceof RSAKey rsa ? new RSASSAVerifier(rsa) : new ECDSAVerifier((ECKey) key);
  }

  /// Whether the `typ` is that of a DPoP proof, ignoring case. A media type without a `/` is the same as with
  /// `application/` in front, RFC 7515 section 4.1.9, so `application/dpop+jwt` is one too.
  private static boolean isType(String type) {
    if (type == null)
      return false;
    String lower = type.toLowerCase(Locale.ROOT);
    return lower.equals(Type) || lower.equals("application/" + Type);
  }

  /// The `htu` of a proof for the request, normalized: the base URL with the path of the request
  private String htu(HttpRequest<?> request) {
    String path = request.uri().getRawPath() != null ? request.uri().getRawPath() : "";
    String basePath = baseUrl.getRawPath() != null ? baseUrl.getRawPath() : "";
    if (basePath.endsWith("/") && path.startsWith("/"))
      basePath = basePath.substring(0, basePath.length() - 1);
    return normalized(baseUrl.getScheme() + "://" + baseUrl.getRawAuthority() + basePath + path);
  }

  /// The URL without query and fragment, and normalized as RFC 3986 section 6.2.2 and 6.2.3 say for the comparison of
  /// RFC 9449 section 4.3: the scheme and the host in lower case, without the default port of the scheme, and with the
  /// path `/` if it has none. The path is normalized too (see [#normalizedPath(String)]).
  ///
  /// @return the normalized URL, or an empty string if it isn't an absolute http or https URL without userinfo
  private static String normalized(String url) {
    URI uri;
    try {
      uri = new URI(url);
    } catch (URISyntaxException e) {
      return "";
    }
    // A URL with userinfo is another URI than the one without, and no request URL has one
    if (uri.getScheme() == null || uri.getHost() == null || uri.getRawUserInfo() != null)
      return "";
    String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
    if (!scheme.equals("http") && !scheme.equals("https"))
      return "";
    int port = uri.getPort();
    boolean defaultPort = port == -1 || scheme.equals("http") && port == 80 || scheme.equals("https") && port == 443;
    String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : normalizedPath(uri.getRawPath());
    return scheme + "://" + uri.getHost().toLowerCase(Locale.ROOT) + (defaultPort ? "" : ":" + port) + path;
  }

  /// The path normalized as RFC 3986 section 6.2.2 says: the hexadecimal digits of its percent-encodings in upper case,
  /// the unreserved characters which are percent-encoded decoded, e.g. `%7E` to `~`, and the dot segments removed, as
  /// section 5.2.4 says
  static String normalizedPath(String path) {
    var encoded = new StringBuilder(path.length());
    for (int i = 0; i < path.length(); i++) {
      char c = path.charAt(i);
      if (c == '%' && i + 2 < path.length() && hex(path.charAt(i + 1)) >= 0 && hex(path.charAt(i + 2)) >= 0) {
        char decoded = (char) (hex(path.charAt(i + 1)) * 16 + hex(path.charAt(i + 2)));
        if (isUnreserved(decoded))
          encoded.append(decoded);
        else
          encoded.append('%').append(Character.toUpperCase(path.charAt(i + 1))).append(Character.toUpperCase(path.charAt(i + 2)));
        i += 2;
      } else {
        encoded.append(c);
      }
    }
    return removeDotSegments(encoded.toString());
  }

  private static int hex(char c) {
    return Character.digit(c, 16);
  }

  /// Whether the character is unreserved, RFC 3986 section 2.3, which percent-encoding it doesn't change
  private static boolean isUnreserved(char c) {
    return c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-' || c == '.' || c == '_' || c == '~';
  }

  /// The path without the dot segments `.` and `..`, RFC 3986 section 5.2.4, of a path which begins with `/`
  private static String removeDotSegments(String path) {
    var output = new java.util.ArrayDeque<String>();
    String[] segments = path.split("/", -1);
    // The first segment is the empty one before the leading /
    for (int i = 1; i < segments.length; i++) {
      String segment = segments[i];
      boolean last = i == segments.length - 1;
      if (segment.equals(".") || segment.equals("..")) {
        if (segment.equals("..") && !output.isEmpty())
          output.removeLast();
        // A path ending in a dot segment ends with /
        if (last)
          output.addLast("");
      } else {
        output.addLast(segment);
      }
    }
    return "/" + String.join("/", output);
  }

  /// The `ath` of an access token, the base64url-encoded SHA-256 hash of its ASCII encoding, RFC 9449 section 4.2
  static String hash(String accessToken) {
    try {
      return Base64URL.encode(MessageDigest.getInstance("SHA-256").digest(accessToken.getBytes(US_ASCII))).toString();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

}
