package com.github.thxmasj.backend.http.inbox;

import static com.github.thxmasj.backend.core.EntitySelector.entityIdFromSession;
import static com.github.thxmasj.backend.core.EntityType.Begin;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.State;
import com.github.thxmasj.backend.core.TransitionModel;
import com.github.thxmasj.backend.http.Headers;
import com.github.thxmasj.backend.http.HttpRequest.Method;
import com.github.thxmasj.backend.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/// The inbox request answering a health check, see [HttpInbox#healthCheck(String)].
///
/// The inbox request is not stored, and has no description. It triggers `Health checked` on a `HealthCheck` entity,
/// which is not stored either, and which responds with `Health reported`, so that the health check needs no database.
final class HealthCheck {

  enum States implements State { Reported }

  /// The health of the application is asked for
  static final EventType<Void, Void> HealthChecked = EventType.of(
      "Health checked",
      UUID.fromString("c41f7a2e-8b3d-4e69-a05c-7d2e9f1b3a68")
  );

  /// The response to the health check
  static final ResponseEventType<Void> HealthReported = new ResponseEventType<>(
      "Health reported",
      UUID.fromString("c41f7a2e-8b3d-4e69-a05c-7d2e9f1b3a69"),
      DataType.none()
  );

  /// The id of the inbox request answering the health check
  static final UUID requestId = UUID.fromString("c41f7a2e-8b3d-4e69-a05c-7d2e9f1b3a6b");

  private static final UUID entityTypeId = UUID.fromString("c41f7a2e-8b3d-4e69-a05c-7d2e9f1b3a6a");

  private static final byte[] OK = "OK".getBytes(UTF_8);

  private HealthCheck() {}

  /// The inbox request answering a `GET` request of the path with `200 OK`
  ///
  /// @throws IllegalArgumentException if the path is not a valid path template
  static HttpInboxRequest<Void> request(String path) {
    PathTemplate template = PathTemplate.parse(Objects.requireNonNull(path, "path"));
    EntityType healthCheck = EntityType.notStored("HealthCheck", entityTypeId, () -> Map.<State, List<TransitionModel<?, ?>>>of(
        Begin, List.of(
            onEvent(HealthChecked).to(States.Reported)
                .trigger(HealthReported).on(HttpInbox.Request).identifiedBy(entityIdFromSession())
                .output()
        ),
        States.Reported, List.of()
    ));
    return HttpInboxRequest.matching(r -> r.method() == Method.GET && template.match(r.uri()) != null)
        .noContent()
        .notStored()
        .process(HealthChecked, healthCheck, HttpInboxRequest.newEntity())
        .response(HealthReported, c -> new HttpResponse<>(
            200,
            "OK",
            Headers.builder()
                .add("Content-Type", "text/plain;charset=UTF-8")
                .add("Cache-Control", "no-store")
                .add("X-Correlation-Id", c.correlationId())
                .build(),
            OK
        ))
        .build("HealthCheckRequest", requestId);
  }

}
