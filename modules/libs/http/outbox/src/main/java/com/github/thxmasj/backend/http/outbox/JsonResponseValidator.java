package com.github.thxmasj.backend.http.outbox;

import static com.github.thxmasj.backend.core.Validated.invalid;

import com.github.thxmasj.backend.core.Validated;
import com.github.thxmasj.backend.http.internal.JsonContentValidator;
import com.github.thxmasj.backend.http.HttpResponse;
import java.util.function.Function;

public class JsonResponseValidator<T> implements Function<HttpResponse<byte[]>, Validated<T>> {

  private final int[] acceptedStatusCodes;
  private final JsonContentValidator<T> jsonContentParser;

  /// Accepts the responses with the status code and parses their JSON content of the type, and, if `validate`
  /// is true, checks it against its Bean Validation constraints. The checks take Hibernate Validator, which the HTTP
  /// modules don't depend on: the application adds it, and `requires org.hibernate.validator` if it is modular.
  ///
  /// @throws IllegalStateException if `validate` is true, but Hibernate Validator is missing
  public JsonResponseValidator(int acceptedStatusCode, Class<T> contentType, boolean validate) {
    this.acceptedStatusCodes = new int[]{acceptedStatusCode};
    this.jsonContentParser = new JsonContentValidator<>(contentType, validate);
  }

  /// Accepts the responses with one of the status codes and parses their JSON content of the type, and, if `validate`
  /// is true, checks it against its Bean Validation constraints. The checks take Hibernate Validator, which the HTTP
  /// modules don't depend on: the application adds it, and `requires org.hibernate.validator` if it is modular.
  ///
  /// @throws IllegalStateException if `validate` is true, but Hibernate Validator is missing
  public JsonResponseValidator(int[] acceptedStatusCodes, Class<T> contentType, boolean validate) {
    this.acceptedStatusCodes = acceptedStatusCodes;
    this.jsonContentParser = new JsonContentValidator<>(contentType, validate);
  }

  @Override
  public Validated<T> apply(HttpResponse<byte[]> response) {
    for (int v : acceptedStatusCodes) {
      if (v == response.statusCode())
        return jsonContentParser.apply(response.body());
    }
    return invalid("Invalid status code: " + response.statusCode());
  }

  /// Accepts the responses with a status code of 200, 201, 202 or 204 and parses their JSON content of the type,
  /// without checking its Bean Validation constraints.
  public static <T> JsonResponseValidator<T> json(Class<T> contentType) {
    return new JsonResponseValidator<>(new int[]{200, 201, 202, 204}, contentType, false);
  }
}
