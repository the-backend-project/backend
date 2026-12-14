package com.github.thxmasj.backend.http.outbox;

import static java.nio.charset.StandardCharsets.US_ASCII;

import com.github.thxmasj.backend.http.HttpRequest.Method;
import com.github.thxmasj.backend.http.HttpResponse;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSSigner;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jose.util.Base64URL;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.net.URI;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/// The key pair a client proves that it holds by DPoP, RFC 9449, generated when it is created: an EC key of P-256,
/// signing with ES256. It makes a new proof for each request, and keeps the nonce each server gave last, section 8 and
/// 9, for its next proofs to that server. Signed with the JDK's own cryptography, by Nimbus.
final class DPoPKey {

  private static final JOSEObjectType Type = new JOSEObjectType("dpop+jwt");
  /// The error of a token endpoint, in the body, or of a resource server, in the `WWW-Authenticate` header, which asks
  /// for a proof with its nonce
  private static final Pattern useNonceError = Pattern.compile("\"error\"\\s*:\\s*\"use_dpop_nonce\"");
  /// A token of RFC 9110 section 5.6.2, e.g. an auth-scheme or the name of an auth-param
  private static final String token = "[!#$%&'*+.^_`|~0-9A-Za-z-]+";
  /// An auth-param of a challenge, RFC 9110 section 11.2, with a value that is a token or a quoted string
  private static final Pattern authParam = Pattern.compile(
      "\\G[\\s,]*(" + token + ")\\s*=\\s*(?:(" + token + ")|\"((?:[^\"\\\\]|\\\\.)*)\")"
  );
  /// The auth-scheme a challenge begins with, after the start of the value or a comma
  private static final Pattern authScheme = Pattern.compile("\\G[\\s,]*(" + token + ")(?=\\s|,|$)");

  private final JWSSigner signer;
  private final JWSHeader header;
  private final Clock clock;
  /// How many servers the nonces are kept of, so that a client calling many, e.g. of webhooks, keeps only those of the
  /// ones it called last
  static final int maxNonces = 100;
  /// The nonce each server gave last, by the origin of its URL, of the [#maxNonces] servers used last
  private final Map<String, String> nonces = Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
    @Override
    protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
      return size() > maxNonces;
    }
  });

  DPoPKey(Clock clock) {
    ECKey key;
    try {
      key = new ECKeyGenerator(Curve.P_256).generate();
      this.signer = new ECDSASigner(key);
    } catch (JOSEException e) {
      throw new IllegalStateException("Could not generate the key of the DPoP proofs", e);
    }
    this.header = new JWSHeader.Builder(JWSAlgorithm.ES256).type(Type).jwk(key.toPublicJWK()).build();
    this.clock = clock;
  }

  /// A new proof for a request, with the nonce the server gave last, if any
  ///
  /// @param accessToken the access token the request is sent with, whose hash is the `ath`, or null for a request
  ///                    without one, e.g. to the token endpoint
  String proof(Method method, URI url, String accessToken) {
    var claims = new JWTClaimsSet.Builder()
        .jwtID(UUID.randomUUID().toString())
        .claim("htm", method.name())
        .claim("htu", htu(url))
        .issueTime(Date.from(clock.instant()));
    if (accessToken != null)
      claims.claim("ath", hash(accessToken));
    String nonce = nonces.get(origin(url));
    if (nonce != null)
      claims.claim("nonce", nonce);
    var jwt = new SignedJWT(header, claims.build());
    try {
      jwt.sign(signer);
    } catch (JOSEException e) {
      throw new IllegalStateException("Could not sign the DPoP proof", e);
    }
    return jwt.serialize();
  }

  /// Keeps the nonce of the response, if it has one, for the next proofs to its server, and tells whether the response
  /// refuses the request for want of it, so that it is to be sent again with a new proof: a token endpoint's 400 with
  /// the error `use_dpop_nonce`, section 8, or a resource server's 401 with that error in its `DPoP` challenge,
  /// section 9
  boolean nonceRequired(URI url, HttpResponse<byte[]> response) {
    var nonce = response.headers().firstValue("DPoP-Nonce").filter(n -> !n.isBlank());
    if (nonce.isEmpty())
      return false;
    nonces.put(origin(url), nonce.get().trim());
    return switch (response.statusCode()) {
      case 400 -> response.body() != null && useNonceError.matcher(new String(response.body(), US_ASCII)).find();
      case 401 -> response.headers().allValues("WWW-Authenticate").stream().anyMatch(DPoPKey::asksForNonce);
      default -> false;
    };
  }

  /// Whether a `WWW-Authenticate` value, which may have several challenges, RFC 9110 section 11.6.1, has a `DPoP`
  /// challenge with the error `use_dpop_nonce`
  static boolean asksForNonce(String value) {
    var scheme = authScheme.matcher(value);
    var param = authParam.matcher(value);
    String current = null;
    int at = 0;
    while (at < value.length()) {
      // A parameter goes first, as the name of one is a token too
      if (param.find(at) && param.start() == at) {
        String paramValue = param.group(2) != null ? param.group(2) : param.group(3).replaceAll("\\\\(.)", "$1");
        if ("DPoP".equalsIgnoreCase(current) && param.group(1).equalsIgnoreCase("error") && paramValue.equals("use_dpop_nonce"))
          return true;
        at = param.end();
      } else if (scheme.find(at) && scheme.start() == at) {
        current = scheme.group(1);
        at = scheme.end();
      } else {
        // A token68 or what isn't a challenge, which has no parameters
        int comma = value.indexOf(',', at + 1);
        at = comma < 0 ? value.length() : comma;
      }
    }
    return false;
  }

  /// The `htu` of a request, its URL without user info, query and fragment, RFC 9449 section 4.2, with the scheme and
  /// host in lower case and without the default port of the scheme, as a server compares it after normalizing it
  private static String htu(URI url) {
    String path = url.getRawPath() == null || url.getRawPath().isEmpty() ? "/" : url.getRawPath();
    return origin(url) + path;
  }

  /// The server a nonce is of, as the origin of its URL: the scheme, host and port, without user info, and without the
  /// default port of the scheme. A host which isn't a server name to [URI], e.g. a name with an underscore as a Docker
  /// service may have, is taken from the authority as it is written.
  ///
  /// @throws IllegalArgumentException if the URL has no scheme or authority
  static String origin(URI url) {
    if (url.getScheme() == null || url.getRawAuthority() == null)
      throw new IllegalArgumentException("A DPoP proof is for an absolute URL with a host, not " + url);
    String scheme = url.getScheme().toLowerCase(Locale.ROOT);
    String defaultPort = scheme.equals("http") ? ":80" : scheme.equals("https") ? ":443" : null;
    if (url.getHost() != null) {
      int port = url.getPort();
      boolean isDefault = port == -1 || defaultPort != null && defaultPort.equals(":" + port);
      return scheme + "://" + url.getHost().toLowerCase(Locale.ROOT) + (isDefault ? "" : ":" + port);
    }
    String authority = url.getRawAuthority();
    authority = authority.substring(authority.lastIndexOf('@') + 1).toLowerCase(Locale.ROOT);
    if (defaultPort != null && authority.endsWith(defaultPort))
      authority = authority.substring(0, authority.length() - defaultPort.length());
    return scheme + "://" + authority;
  }

  /// The `ath` of an access token, the base64url-encoded SHA-256 hash of its ASCII encoding, RFC 9449 section 4.2
  private static String hash(String accessToken) {
    try {
      return Base64URL.encode(MessageDigest.getInstance("SHA-256").digest(accessToken.getBytes(US_ASCII))).toString();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

}
