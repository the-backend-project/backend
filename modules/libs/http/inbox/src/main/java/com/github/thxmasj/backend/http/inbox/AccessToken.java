package com.github.thxmasj.backend.http.inbox;

import java.time.Instant;
import java.util.List;

/// The claims of an access token which an [AccessTokenVerifier] found valid
///
/// @param subject  the `sub` claim
/// @param clientId the `client_id` claim
/// @param scopes   the scopes of the `scope` claim
/// @param jkt      the JWK SHA-256 thumbprint of the key the token is bound to by DPoP, its `cnf.jkt` of RFC 9449 section
///                 6.1, so that it is only accepted with a DPoP proof made with the key, or null for a bearer token
/// @param issuedAt when the token was issued, its `iat` claim, or null if it has none, though RFC 9068 requires it
public record AccessToken(String subject, String clientId, List<String> scopes, String jkt, Instant issuedAt) {}
