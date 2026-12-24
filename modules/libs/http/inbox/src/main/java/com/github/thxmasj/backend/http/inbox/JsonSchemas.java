package com.github.thxmasj.backend.http.inbox;

import java.lang.annotation.Annotation;
import java.util.HashSet;
import java.util.Set;
import tools.jackson.databind.BeanProperty;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.cfg.DateTimeFeature;
import tools.jackson.databind.deser.SettableBeanProperty;
import tools.jackson.databind.deser.bean.BeanDeserializerBase;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.jsonFormatVisitors.JsonAnyFormatVisitor;
import tools.jackson.databind.jsonFormatVisitors.JsonArrayFormatVisitor;
import tools.jackson.databind.jsonFormatVisitors.JsonBooleanFormatVisitor;
import tools.jackson.databind.jsonFormatVisitors.JsonFormatTypes;
import tools.jackson.databind.jsonFormatVisitors.JsonFormatVisitable;
import tools.jackson.databind.jsonFormatVisitors.JsonFormatVisitorWrapper;
import tools.jackson.databind.jsonFormatVisitors.JsonIntegerFormatVisitor;
import tools.jackson.databind.jsonFormatVisitors.JsonMapFormatVisitor;
import tools.jackson.databind.jsonFormatVisitors.JsonNullFormatVisitor;
import tools.jackson.databind.jsonFormatVisitors.JsonNumberFormatVisitor;
import tools.jackson.databind.jsonFormatVisitors.JsonObjectFormatVisitor;
import tools.jackson.databind.jsonFormatVisitors.JsonStringFormatVisitor;
import tools.jackson.databind.jsonFormatVisitors.JsonValueFormat;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/// The JSON Schema of the JSON a class is read from, made with Jackson's own introspection of the class, configured as
/// the inbox parses the content of a request, so that the names, types and formats of its properties, and the values of
/// its enums, are those Jackson reads, its annotations included. The properties of an object are those its deserializer
/// sets, so that one Jackson only writes, e.g. a getter without a setter, is left out, and one it only reads is in. An
/// object takes no properties but its own, as the content of a request is parsed failing on unknown properties.
///
/// A property is required if Jackson's `@JsonProperty(required = true)` or one of the Bean Validation constraints
/// `@NotNull`, `@NotEmpty` and `@NotBlank` says so. Where the application has Bean Validation, its constraints on the
/// sizes, patterns and bounds of values are put in the schema too. A class which refers to itself, directly or through
/// another, is an object of any properties where it recurs.
final class JsonSchemas {

  private static final JsonNodeFactory nodes = JsonNodeFactory.instance;
  // The defaults of the inbox's parser, e.g. enums by name rather than by toString, but dates as text, as a client sends
  // them, rather than as the numbers Jackson 2's defaults would describe them as
  private static final ObjectMapper mapper = JsonMapper.builderWithJackson2Defaults()
      .disable(DateTimeFeature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE)
      .disable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS)
      .build();
  private static final boolean beanValidation = beanValidationPresent();

  private JsonSchemas() {}

  /// The schema of the JSON the class is read from
  static ObjectNode of(Class<?> type) {
    var visitor = new Visitor(new HashSet<>());
    mapper.acceptJsonFormatVisitor(type, visitor);
    return visitor.done();
  }

  private static boolean beanValidationPresent() {
    try {
      // With a constant name, native-image resolves the class at build time
      Class.forName("jakarta.validation.constraints.NotNull");
      return true;
    } catch (ClassNotFoundException | LinkageError e) {
      return false;
    }
  }

  /// Makes the schema of one value
  private static final class Visitor implements JsonFormatVisitorWrapper {

    private final ObjectNode schema = nodes.objectNode();
    /// The types of the objects being described, in which a type found again recurs
    private final Set<JavaType> enclosing;
    /// The type of the object this visitor describes, which is enclosing until it is described
    private JavaType object;
    private SerializationContext context;

    Visitor(Set<JavaType> enclosing) {
      this.enclosing = enclosing;
    }

    @Override
    public SerializationContext getContext() {
      return context;
    }

    @Override
    public void setContext(SerializationContext context) {
      this.context = context;
    }

    /// The schema of a value of the type, written by its serializer
    private ObjectNode schema(JsonFormatVisitable visitable, JavaType type) {
      var visitor = new Visitor(enclosing);
      visitor.setContext(context);
      visitable.acceptJsonFormatVisitor(visitor, type);
      return visitor.done();
    }

    /// The schema, once the serializer has visited the value, and the properties of an object
    private ObjectNode done() {
      if (object != null)
        enclosing.remove(object);
      return schema;
    }

    private ObjectNode schema(BeanProperty property) {
      ValueSerializer<Object> serializer = context.findPrimaryPropertySerializer(property.getType(), property);
      ObjectNode schema = schema(serializer, property.getType());
      String description = property.getMetadata().getDescription();
      if (description != null && !description.isEmpty())
        schema.put("description", description);
      if (beanValidation)
        Constraints.add(property, schema);
      return schema;
    }

    @Override
    public JsonObjectFormatVisitor expectObjectFormat(JavaType type) {
      schema.put("type", "object");
      // A type which recurs is an object of any properties, rather than described forever
      if (!enclosing.add(type))
        return null;
      object = type;
      ObjectNode properties = schema.putObject("properties");
      ArrayNode required = nodes.arrayNode();
      BeanDeserializerBase deserializer = beanDeserializer(type);
      if (deserializer != null) {
        // The properties the deserializer sets, rather than those the serializer writes, which it is told of
        for (var iterator = deserializer.properties(); iterator.hasNext(); ) {
          SettableBeanProperty property = iterator.next();
          properties.set(property.getName(), schema(property));
          if (property.isRequired() || (beanValidation && Constraints.required(property)))
            required.add(property.getName());
        }
        if (!required.isEmpty())
          schema.set("required", required);
        // An any setter takes the other properties
        schema.put("additionalProperties", deserializer.hasAnySetter());
        return null;
      }
      schema.put("additionalProperties", false);
      return new JsonObjectFormatVisitor.Base(context) {
        @Override
        public void property(BeanProperty property) {
          add(property, true);
        }

        @Override
        public void optionalProperty(BeanProperty property) {
          add(property, false);
        }

        @Override
        public void property(String name, JsonFormatVisitable handler, JavaType propertyType) {
          properties.set(name, schema(handler, propertyType));
          required.add(name);
          schema.set("required", required);
        }

        @Override
        public void optionalProperty(String name, JsonFormatVisitable handler, JavaType propertyType) {
          properties.set(name, schema(handler, propertyType));
        }

        private void add(BeanProperty property, boolean isRequired) {
          properties.set(property.getName(), schema(property));
          if (isRequired || (beanValidation && Constraints.required(property))) {
            required.add(property.getName());
            schema.set("required", required);
          }
        }
      };
    }

    /// The deserializer of a type read as a bean, or null if it is read otherwise, e.g. by a creator taking one value
    private static BeanDeserializerBase beanDeserializer(JavaType type) {
      ValueDeserializer<Object> deserializer = mapper._deserializationContext().findRootValueDeserializer(type);
      return deserializer instanceof BeanDeserializerBase bean ? bean : null;
    }

    @Override
    public JsonArrayFormatVisitor expectArrayFormat(JavaType type) {
      schema.put("type", "array");
      return new JsonArrayFormatVisitor.Base(context) {
        @Override
        public void itemsFormat(JsonFormatVisitable handler, JavaType elementType) {
          schema.set("items", schema(handler, elementType));
        }

        @Override
        public void itemsFormat(JsonFormatTypes format) {
          schema.putObject("items").put("type", format.value());
        }
      };
    }

    @Override
    public JsonStringFormatVisitor expectStringFormat(JavaType type) {
      schema.put("type", "string");
      return new JsonStringFormatVisitor() {
        @Override
        public void format(JsonValueFormat format) {
          schema.put("format", format.toString());
        }

        @Override
        public void enumTypes(Set<String> values) {
          ArrayNode array = schema.putArray("enum");
          values.forEach(array::add);
        }
      };
    }

    @Override
    public JsonNumberFormatVisitor expectNumberFormat(JavaType type) {
      schema.put("type", "number");
      return null;
    }

    @Override
    public JsonIntegerFormatVisitor expectIntegerFormat(JavaType type) {
      schema.put("type", "integer");
      return null;
    }

    @Override
    public JsonBooleanFormatVisitor expectBooleanFormat(JavaType type) {
      schema.put("type", "boolean");
      return null;
    }

    @Override
    public JsonNullFormatVisitor expectNullFormat(JavaType type) {
      schema.put("type", "null");
      return null;
    }

    @Override
    public JsonAnyFormatVisitor expectAnyFormat(JavaType type) {
      // Any value, for which the schema is empty
      return null;
    }

    @Override
    public JsonMapFormatVisitor expectMapFormat(JavaType type) {
      schema.put("type", "object");
      return new JsonMapFormatVisitor.Base(context) {
        @Override
        public void valueFormat(JsonFormatVisitable handler, JavaType valueType) {
          schema.set("additionalProperties", schema(handler, valueType));
        }
      };
    }

  }

  /// The Bean Validation constraints of a property, in a class of its own, which is loaded only if the application has
  /// Bean Validation
  private static final class Constraints {

    static boolean required(BeanProperty property) {
      return has(property, jakarta.validation.constraints.NotNull.class)
          || has(property, jakarta.validation.constraints.NotEmpty.class)
          || has(property, jakarta.validation.constraints.NotBlank.class);
    }

    static void add(BeanProperty property, ObjectNode schema) {
      String type = schema.path("type").asString("");
      var size = property.getAnnotation(jakarta.validation.constraints.Size.class);
      boolean notEmpty = has(property, jakarta.validation.constraints.NotEmpty.class);
      boolean notBlank = has(property, jakarta.validation.constraints.NotBlank.class);
      switch (type) {
        case "string" -> {
          int min = Math.max(size != null ? size.min() : 0, notEmpty || notBlank ? 1 : 0);
          if (min > 0)
            schema.put("minLength", min);
          if (size != null && size.max() != Integer.MAX_VALUE)
            schema.put("maxLength", size.max());
          var pattern = property.getAnnotation(jakarta.validation.constraints.Pattern.class);
          if (pattern != null)
            schema.put("pattern", pattern.regexp());
          if (notBlank)
            schema.put("pattern", pattern != null ? pattern.regexp() : ".*\\S.*");
          if (has(property, jakarta.validation.constraints.Email.class))
            schema.put("format", "email");
        }
        case "array" -> {
          int min = Math.max(size != null ? size.min() : 0, notEmpty ? 1 : 0);
          if (min > 0)
            schema.put("minItems", min);
          if (size != null && size.max() != Integer.MAX_VALUE)
            schema.put("maxItems", size.max());
        }
        case "object" -> {
          int min = Math.max(size != null ? size.min() : 0, notEmpty ? 1 : 0);
          if (min > 0)
            schema.put("minProperties", min);
          if (size != null && size.max() != Integer.MAX_VALUE)
            schema.put("maxProperties", size.max());
        }
        case "integer", "number" -> {
          var min = property.getAnnotation(jakarta.validation.constraints.Min.class);
          if (min != null)
            schema.put("minimum", min.value());
          var max = property.getAnnotation(jakarta.validation.constraints.Max.class);
          if (max != null)
            schema.put("maximum", max.value());
          var decimalMin = property.getAnnotation(jakarta.validation.constraints.DecimalMin.class);
          if (decimalMin != null)
            schema.put(decimalMin.inclusive() ? "minimum" : "exclusiveMinimum", new java.math.BigDecimal(decimalMin.value()));
          var decimalMax = property.getAnnotation(jakarta.validation.constraints.DecimalMax.class);
          if (decimalMax != null)
            schema.put(decimalMax.inclusive() ? "maximum" : "exclusiveMaximum", new java.math.BigDecimal(decimalMax.value()));
          if (has(property, jakarta.validation.constraints.Positive.class))
            schema.put("exclusiveMinimum", 0);
          if (has(property, jakarta.validation.constraints.PositiveOrZero.class))
            schema.put("minimum", 0);
          if (has(property, jakarta.validation.constraints.Negative.class))
            schema.put("exclusiveMaximum", 0);
          if (has(property, jakarta.validation.constraints.NegativeOrZero.class))
            schema.put("maximum", 0);
        }
        default -> {}
      }
    }

    private static boolean has(BeanProperty property, Class<? extends Annotation> annotation) {
      return property.getAnnotation(annotation) != null;
    }

  }

}
