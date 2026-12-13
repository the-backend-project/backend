package com.github.thxmasj.backend.http.inbox;

import jakarta.annotation.Nullable;

/// A refused request, answered with the status code and, if there is a challenge, a `WWW-Authenticate` header with it
///
/// @param statusCode the status code of the response
/// @param challenge the value of the `WWW-Authenticate` header of the response, if any
/// @param reason the detail of the response
public record Refused(int statusCode, @Nullable String challenge, String reason) {}
