package com.github.thxmasj.backend.http.internal;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.thxmasj.backend.core.Validated.Invalid;
import com.github.thxmasj.backend.core.Validated.Valid;
import jakarta.validation.constraints.NotBlank;
import org.junit.jupiter.api.Test;

/// Hibernate Validator is an optional dependency of the module, so it is on the classpath of its tests.
public class JsonContentValidatorTest {

  public record Order(@NotBlank String item) {}

  @Test
  public void contentBreakingItsConstraintsIsInvalid() {
    assertThat(new JsonContentValidator<>(Order.class, true).apply("{\"item\":\" \"}".getBytes(UTF_8)))
        .isEqualTo(new Invalid<>("item: must not be blank"));
  }

  @Test
  public void constraintsAreNotCheckedIfNotAskedTo() {
    assertThat(new JsonContentValidator<>(Order.class, false).apply("{\"item\":\" \"}".getBytes(UTF_8)))
        .isEqualTo(new Valid<>(new Order(" ")));
  }

  @Test
  public void contentWithUnknownPropertiesIsInvalid() {
    assertThat(new JsonContentValidator<>(Order.class, true).apply("{\"item\":\"a\",\"x\":1}".getBytes(UTF_8)))
        .isInstanceOf(Invalid.class);
  }

}
