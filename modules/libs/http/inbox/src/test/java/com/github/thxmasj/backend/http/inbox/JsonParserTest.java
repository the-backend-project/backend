package com.github.thxmasj.backend.http.inbox;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.thxmasj.backend.core.Validated.Valid;
import com.github.thxmasj.backend.http.Headers;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpRequest.Method;
import java.net.URI;
import org.junit.jupiter.api.Test;

/// The module doesn't depend on Hibernate Validator, which is an optional dependency of the HTTP module, so these tests
/// run without it, as an application that doesn't add it.
public class JsonParserTest {

  public record Order(String item) {}

  @Test
  public void contentIsParsedWithoutHibernateValidator() {
    var request = new HttpRequest<>(Method.PUT, URI.create("/orders/1"), Headers.of(), "{\"item\":\" \"}".getBytes(UTF_8));
    assertThat(HttpInbox.jsonParser(Order.class).apply(request)).isEqualTo(new Valid<>(new Order(" ")));
  }

  @Test
  public void checkingConstraintsWithoutHibernateValidatorFails() {
    assertThatThrownBy(() -> HttpInbox.jsonParser(Order.class, true))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("takes Hibernate Validator");
  }

}
