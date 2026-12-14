package com.github.thxmasj.backend.http.internal;

import static java.util.stream.Collectors.joining;

import com.fasterxml.jackson.annotation.JsonInclude.Include;
import com.github.thxmasj.backend.core.Validated;
import com.github.thxmasj.backend.core.Validated.Invalid;
import com.github.thxmasj.backend.core.Validated.Valid;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import java.util.function.Function;
import org.hibernate.validator.messageinterpolation.ParameterMessageInterpolator;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.cfg.DateTimeFeature;
import tools.jackson.databind.json.JsonMapper;

/// Parses JSON content, and checks it against its Bean Validation constraints if asked to and Hibernate Validator is on
/// the classpath. Hibernate Validator is an optional dependency, as it adds to the native compilation of an application
/// that parses JSON content.
public final class JsonContentValidator<T> implements Function<byte[], Validated<T>> {

  private final Class<T> contentType;
  private final boolean validate;

  // Jackson 2 defaults keep validation as strict as before, e.g. failing on unknown properties
  private static final ObjectMapper objectMapper = JsonMapper.builderWithJackson2Defaults()
      .disable(DateTimeFeature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE)
      .changeDefaultPropertyInclusion(incl -> incl.withValueInclusion(Include.NON_NULL).withContentInclusion(Include.NON_NULL))
      .build();

  private static final boolean beanValidationAvailable = isPresent("org.hibernate.validator.HibernateValidator");

  public JsonContentValidator(Class<T> contentType, boolean validate) {
    this.contentType = contentType;
    this.validate = validate && beanValidationAvailable;
  }

  @Override
  public Validated<T> apply(byte[] content) {
    if (contentType == Void.class) {
      return new Valid<>(null);
    } else {
      try {
        T value = objectMapper.readValue(content, contentType);
        String violations = validate ? BeanValidation.violations(value) : "";
        return violations.isEmpty() ? new Valid<>(value) : new Invalid<>(violations);
      } catch (JacksonException e) {
        return new Invalid<>("Failed to parse content with " + contentType.getName() + ": " + e.getMessage());
      }
    }
  }

  private static boolean isPresent(String className) {
    try {
      // With a constant name, native-image resolves the class at build time
      Class.forName(className);
      return true;
    } catch (ClassNotFoundException | LinkageError e) {
      return false;
    }
  }

  /// Holds the Bean Validation types, so that they are loaded only when Hibernate Validator is present.
  private static final class BeanValidation {

    private static final Validator validator = Validation.byDefaultProvider()
        .configure()
        .messageInterpolator(new ParameterMessageInterpolator())
        .buildValidatorFactory()
        .getValidator();

    /// The violations of the value's constraints, or an empty string if there are none.
    static String violations(Object value) {
      return validator.validate(value).stream()
          .map(v -> v.getPropertyPath() + ": " + v.getMessage())
          .collect(joining(", "));
    }
  }

}
