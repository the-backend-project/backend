package com.github.thxmasj.backend.http.inbox;

import com.github.thxmasj.backend.core.Validated;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.internal.JsonContentValidator;
import java.util.function.Function;

/// Parses the JSON body of a request into the content type, and checks its Bean Validation constraints if it
/// validates, given by [HttpInbox#jsonParser(Class, boolean)]. An inbox request whose content parser it is keeps the
/// content type in its [RequestDescription].
///
/// @param <T> the content type
public final class JsonParser<T> implements Function<HttpRequest<byte[]>, Validated<T>> {

  private final Class<T> contentType;
  private final boolean validates;
  private final JsonContentValidator<T> jsonContentParser;

  JsonParser(Class<T> contentType, boolean validates) {
    this.contentType = contentType;
    this.validates = validates;
    this.jsonContentParser = new JsonContentValidator<>(contentType, validates);
  }

  @Override
  public Validated<T> apply(HttpRequest<byte[]> request) {
    return jsonContentParser.apply(request.body());
  }

  /// The type the body is parsed into
  public Class<T> contentType() {
    return contentType;
  }

  /// Whether the content is checked against its Bean Validation constraints
  public boolean validates() {
    return validates;
  }

}
