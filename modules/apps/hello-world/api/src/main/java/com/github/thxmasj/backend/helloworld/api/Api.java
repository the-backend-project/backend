package com.github.thxmasj.backend.helloworld.api;

import static com.github.thxmasj.backend.helloworld.Greetings.Greeting;
import static com.github.thxmasj.backend.helloworld.Greetings.GreetingRequested;
import static com.github.thxmasj.backend.helloworld.Greetings.GreetingResponseCreated;
import static com.github.thxmasj.backend.core.EntitySelector.entityIdFromSession;
import static com.github.thxmasj.backend.core.EntityType.Begin;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequest.newEntity;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.State;
import com.github.thxmasj.backend.core.TransitionModel;
import com.github.thxmasj.backend.http.Headers;
import com.github.thxmasj.backend.http.HttpRequest.Method;
import com.github.thxmasj.backend.http.HttpResponse;
import com.github.thxmasj.backend.http.inbox.HttpInbox;
import com.github.thxmasj.backend.http.inbox.HttpInboxRequest;
import com.github.thxmasj.backend.http.inbox.ResponseEventType;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/// The HTTP API of the hello world: its requests, which create the greetings of the domain, and the page they are
/// answered with.
public interface Api {

  /// A `GET /`, which creates a greeting and is answered with its page
  HttpInboxRequest<Void> GreetingRequest = HttpInboxRequest
      .matching(Method.GET, "/")
      .noContent()
      .process(GreetingRequested, Greeting, newEntity())
      .response(
          GreetingResponseCreated,
          c -> new HttpResponse<>(
              200,
              "OK",
              Headers.of("Content-Type", "text/html;charset=UTF-8", "X-Correlation-Id", c.correlationId()),
              page(c.input(), c.correlationId()).getBytes(StandardCharsets.UTF_8)
          )
      )
      .build("GreetingRequest", UUID.fromString("5e3d4a8c-0f2b-4c6e-b1d7-9a8f7e6d5c4b"));

  /// The health check is asked for
  EventType<Void, Void> HealthChecked = EventType.of("Health checked", UUID.fromString("c41f7a2e-8b3d-4e69-a05c-7d2e9f1b3a68"));

  /// The response of the health check
  ResponseEventType<Void> HealthReported = new ResponseEventType<>(
      "Health reported",
      UUID.fromString("c41f7a2e-8b3d-4e69-a05c-7d2e9f1b3a69"),
      DataType.none()
  );

  /// A health check, an entity of the session only, which is answered as long as the process serves HTTP, and needs no
  /// database
  EntityType HealthCheck = EntityType.notStored("HealthCheck", UUID.fromString("c41f7a2e-8b3d-4e69-a05c-7d2e9f1b3a6a"), () -> Map.<State, List<TransitionModel<?, ?>>>of(
      Begin, List.of(
          onEvent(HealthChecked).to(HealthCheckStates.Reported)
              .trigger(HealthReported).on(HttpInbox.Request).identifiedBy(entityIdFromSession())
              .output()
      ),
      HealthCheckStates.Reported, List.of()
  ));

  enum HealthCheckStates implements State { Reported }

  /// A `GET /health`, answered with `200 OK`. It isn't stored, neither the request nor the health check, and is matched
  /// by a predicate, so that it has no description, and is neither in the OpenAPI description nor a tool of the MCP
  /// server.
  HttpInboxRequest<Void> HealthRequest = HttpInboxRequest
      .matching(r -> r.method() == Method.GET && r.uri().getPath().equals("/health"))
      .noContent()
      .notStored()
      .process(HealthChecked, HealthCheck, newEntity())
      .response(
          HealthReported,
          _ -> new HttpResponse<>(200, "OK", Headers.of("Content-Type", "text/plain"), "OK".getBytes(StandardCharsets.UTF_8))
      )
      .build("HealthRequest", UUID.fromString("c41f7a2e-8b3d-4e69-a05c-7d2e9f1b3a6b"));

  /// The inbox of the application, whose entity types are those to create the state machine with: the requests, and the
  /// greetings and health checks they trigger events on. The backoffice reads the entities with them too. It serves an OpenAPI
  /// description of the requests at `GET /openapi.json`.
  HttpInbox Inbox = HttpInbox.of(List.of(HealthRequest, GreetingRequest)).openApi("/openapi.json", "Hello world");

  private static String page(String greetingId, String correlationId) {
    return """
        <!DOCTYPE html>
        <html lang="en">
        <head><meta charset="utf-8"><title>Hello, world!</title></head>
        <body>
        <h1>Hello, world!</h1>
        <p>Greeting <code>%s</code>, correlation id <code>%s</code>.</p>
        </body>
        </html>
        """.formatted(escape(greetingId), escape(correlationId));
  }

  /// The correlation id is taken from a request header, so it must not be trusted
  private static String escape(String s) {
    return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
  }

}
