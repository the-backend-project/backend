package com.github.thxmasj.backend.http.inbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/// The schemas of content classes, as Jackson reads them
public class JsonSchemasTest {

  private static final JsonMapper mapper = JsonMapper.builder().build();

  enum Size_ {SMALL, LARGE}

  record Line(String item, int quantity) {}

  record Order(
      @JsonProperty(value = "order_number", required = true) String orderNumber,
      @JsonPropertyDescription("Where the order is sent") String address,
      List<Line> lines,
      Map<String, BigDecimal> prices,
      Size_ size,
      boolean express,
      long weight,
      double rating,
      Optional<String> note,
      UUID customerId,
      LocalDate deliveryDate,
      OffsetDateTime placedAt,
      Line gift
  ) {}

  record Constrained(
      @NotNull String required,
      @NotBlank @Size(max = 10) String name,
      @NotEmpty List<String> tags,
      @Pattern(regexp = "[A-Z]{3}") String currency,
      @Email String email,
      @Min(1) @Max(99) int quantity,
      @Positive BigDecimal amount
  ) {}

  record Node(String name, List<Node> children) {}

  enum Colour {
    RED;

    @Override
    public String toString() {
      return "red";
    }
  }

  record Painted(Colour colour) {}

  /// A class Jackson reads otherwise than it writes it
  public static final class Account {
    private String name;
    private String password;

    public String getName() {
      return name;
    }

    public void setName(String name) {
      this.name = name;
    }

    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    @NotBlank
    public void setPassword(String password) {
      this.password = password;
    }

    // Written, but not read
    public int getTotal() {
      return 0;
    }
  }

  /// A class which takes any other properties too
  public static final class Extensible {
    public String name;

    @JsonAnySetter
    public void set(String name, Object value) {}
  }

  private static String schema(Class<?> type) {
    return mapper.writeValueAsString(JsonSchemas.of(type));
  }

  @Test
  public void describesTheProperties() {
    assertThat(mapper.readTree(schema(Order.class))).isEqualTo(mapper.readTree("""
        {
          "type": "object",
          "properties": {
            "order_number": {"type": "string"},
            "address": {"type": "string", "description": "Where the order is sent"},
            "lines": {
              "type": "array",
              "items": {
                "type": "object",
                "properties": {"item": {"type": "string"}, "quantity": {"type": "integer"}},
                "additionalProperties": false
              }
            },
            "prices": {"type": "object", "additionalProperties": {"type": "number"}},
            "size": {"type": "string", "enum": ["SMALL", "LARGE"]},
            "express": {"type": "boolean"},
            "weight": {"type": "integer"},
            "rating": {"type": "number"},
            "note": {"type": "string"},
            "customerId": {"type": "string", "format": "uuid"},
            "deliveryDate": {"type": "string", "format": "date"},
            "placedAt": {"type": "string", "format": "date-time"},
            "gift": {
              "type": "object",
              "properties": {"item": {"type": "string"}, "quantity": {"type": "integer"}},
              "additionalProperties": false
            }
          },
          "additionalProperties": false,
          "required": ["order_number"]
        }
        """));
  }

  @Test
  public void putsTheBeanValidationConstraintsInTheSchema() {
    assertThat(mapper.readTree(schema(Constrained.class))).isEqualTo(mapper.readTree("""
        {
          "type": "object",
          "properties": {
            "required": {"type": "string"},
            "name": {"type": "string", "minLength": 1, "maxLength": 10, "pattern": ".*\\\\S.*"},
            "tags": {"type": "array", "items": {"type": "string"}, "minItems": 1},
            "currency": {"type": "string", "pattern": "[A-Z]{3}"},
            "email": {"type": "string", "format": "email"},
            "quantity": {"type": "integer", "minimum": 1, "maximum": 99},
            "amount": {"type": "number", "exclusiveMinimum": 0}
          },
          "additionalProperties": false,
          "required": ["required", "name", "tags"]
        }
        """));
  }

  @Test
  public void describesARecurringTypeAsAnObject() {
    assertThat(mapper.readTree(schema(Node.class))).isEqualTo(mapper.readTree("""
        {
          "type": "object",
          "properties": {
            "name": {"type": "string"},
            "children": {"type": "array", "items": {"type": "object"}}
          },
          "additionalProperties": false
        }
        """));
  }

  @Test
  public void describesEnumsByTheValuesTheParserReads() {
    assertThat(mapper.readTree(schema(Painted.class)).path("properties").path("colour").path("enum"))
        .isEqualTo(mapper.readTree("[\"RED\"]"));
  }

  @Test
  public void describesThePropertiesJacksonReads() {
    assertThat(mapper.readTree(schema(Account.class))).isEqualTo(mapper.readTree("""
        {
          "type": "object",
          "properties": {
            "name": {"type": "string"},
            "password": {"type": "string", "minLength": 1, "pattern": ".*\\\\S.*"}
          },
          "additionalProperties": false,
          "required": ["password"]
        }
        """));
  }

  @Test
  public void takesOtherPropertiesOfAClassWithAnAnySetter() {
    assertThat(mapper.readTree(schema(Extensible.class)).path("additionalProperties").asBoolean()).isTrue();
  }

}
