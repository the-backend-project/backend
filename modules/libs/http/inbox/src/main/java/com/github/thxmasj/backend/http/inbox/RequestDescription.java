package com.github.thxmasj.backend.http.inbox;

import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.http.HttpRequest.Method;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import tools.jackson.databind.node.ObjectNode;

/// What a client needs to know to send the requests of an inbox request, given by [HttpInboxRequest#description()]:
/// its method and path, its content, where its message id and the ids of the entities its processes trigger events
/// on are in the request, and how it is authorized. The inbox makes an OpenAPI description of the requests of it (see
/// [HttpInbox#openApi(String, String)]), and the MCP server a tool an agent calls.
///
/// @param name          the name of the inbox request
/// @param endpoint      the method and path of its requests
/// @param content       the content of its requests
/// @param messageId     where a request gives its message id, or empty if the requests are not deduplicated
/// @param authorization how its requests are authorized
/// @param processes     the events its requests trigger on the application, in the order they are tried
/// @param rollback      the requests rolling back one of its requests, or empty if it can't be rolled back
public record RequestDescription(
    String name,
    Endpoint endpoint,
    Content content,
    Optional<Value> messageId,
    Authorization authorization,
    List<Process> processes,
    Optional<Rollback> rollback
) {

  public RequestDescription {
    Objects.requireNonNull(name);
    Objects.requireNonNull(endpoint);
    Objects.requireNonNull(content);
    Objects.requireNonNull(messageId);
    Objects.requireNonNull(authorization);
    processes = List.copyOf(processes);
    Objects.requireNonNull(rollback);
  }

  /// The method and path of requests
  ///
  /// @param method         the method
  /// @param pathTemplate   the path, with a parameter, `{name}`, for each segment which varies, e.g. `/orders/{orderId}`
  /// @param pathParameters the names of the parameters, in the order they are in the path
  public record Endpoint(Method method, String pathTemplate, List<String> pathParameters) {

    public Endpoint {
      Objects.requireNonNull(method);
      Objects.requireNonNull(pathTemplate);
      pathParameters = List.copyOf(pathParameters);
    }

  }

  /// The content of requests
  public sealed interface Content {

    /// The requests have no content, or it is ignored
    record None() implements Content {}

    /// The content is JSON of the type, parsed with [HttpInbox#jsonParser(Class, boolean)]
    ///
    /// @param type      the type of the content
    /// @param validated whether the content is checked against its Bean Validation constraints
    record Json(Class<?> type, boolean validated) implements Content {

      public Json {
        Objects.requireNonNull(type);
      }

      /// The JSON Schema of the content, made with Jackson's own introspection of the type, configured as the inbox
      /// parses it, so that its properties, their names, types and formats, and the values of its enums are those
      /// Jackson reads. An object takes no properties but its own, as the content is parsed failing on unknown ones. A
      /// property is required if `@JsonProperty(required = true)`, `@NotNull`, `@NotEmpty` or `@NotBlank` says so,
      /// and where the application has Bean Validation, the constraints on the sizes, patterns and bounds of values
      /// are in the schema too. A type which refers to itself is an object of any properties where it recurs.
      ///
      /// @return a new schema, which the caller may change
      public ObjectNode schema() {
        return JsonSchemas.of(type);
      }

    }

    /// The content is parsed by a function, which doesn't say what it takes
    record Undescribed() implements Content {}

  }

  /// How requests are authorized
  public sealed interface Authorization {

    /// The requests are not authorized: anyone may send them
    record None() implements Authorization {}

    /// The requests are authorized by an access token with the scopes, by one of the authorizers of [HttpInbox] of
    /// access tokens, e.g. [HttpInbox#bearerToken(AccessTokenVerifier, String...)]
    ///
    /// @param scopes  the scopes the token must have, or none if any token the verifier finds valid will do
    /// @param schemes the schemes the token may be sent with: `Bearer`, `DPoP` for a token bound to a key, or both
    record AccessToken(List<String> scopes, Set<PresentedToken.Scheme> schemes) implements Authorization {

      public AccessToken {
        scopes = List.copyOf(scopes);
        schemes = Set.copyOf(schemes);
      }

      /// Whether the token may be sent as a bearer token, rather than bound to a key by DPoP only
      public boolean takesBearerToken() {
        return schemes.contains(PresentedToken.Scheme.Bearer);
      }

    }

    /// The requests are authorized by a function, which doesn't say what it requires
    record Undescribed() implements Authorization {}

  }

  /// Where a request gives a value, such as its message id or the id of an entity
  public sealed interface Value {

    /// The value is the parameter of the path with the name
    record PathParameter(String name) implements Value {

      public PathParameter {
        Objects.requireNonNull(name);
      }

    }

    /// The value is read from the request or its content by a function, which doesn't say where
    record Undescribed() implements Value {}

  }

  /// The event a request triggers on the application
  ///
  /// @param condition  describes the content of the requests the process is taken for, as given to
  ///                   [HttpInboxRequest#when(String, java.util.function.Predicate)], or empty for any content
  /// @param eventType  the event type triggered
  /// @param entityType the entity type of the entity the event is triggered on
  /// @param entity     which entity the event is triggered on
  public record Process(Optional<String> condition, EventType<?, ?> eventType, EntityType entityType, Entity entity) {

    public Process {
      Objects.requireNonNull(condition);
      Objects.requireNonNull(eventType);
      Objects.requireNonNull(entityType);
      Objects.requireNonNull(entity);
    }

  }

  /// Which entity a request triggers an event on
  public sealed interface Entity {

    /// A new entity for every request, see [HttpInboxRequest#newEntity()]
    record New() implements Entity {}

    /// The existing entity with the id the request gives, see [HttpInboxRequest#pathEntityId(String)]
    ///
    /// @param id where the request gives the id of the entity
    record Existing(Value id) implements Entity {

      public Existing {
        Objects.requireNonNull(id);
      }

    }

    /// The entity is selected by a function, which doesn't say how
    record Undescribed() implements Entity {}

  }

  /// The requests rolling back a request
  ///
  /// @param endpoint      the method and path of the rollbacks
  /// @param content       the content of the rollbacks
  /// @param messageId     where a rollback gives the message id of the request it rolls back
  /// @param authorization how the rollbacks are authorized
  public record Rollback(Endpoint endpoint, Content content, Value messageId, Authorization authorization) {

    public Rollback {
      Objects.requireNonNull(endpoint);
      Objects.requireNonNull(content);
      Objects.requireNonNull(messageId);
      Objects.requireNonNull(authorization);
    }

  }

}
