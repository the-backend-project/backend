package com.github.thxmasj.backend.helloworld.api;

import static com.github.thxmasj.backend.helloworld.Greetings.Greeting;
import static com.github.thxmasj.backend.helloworld.Greetings.GreetingRequested;
import static com.github.thxmasj.backend.helloworld.Greetings.GreetingResponseCreated;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequest.newEntity;

import com.github.thxmasj.backend.http.Headers;
import com.github.thxmasj.backend.http.HttpRequest.Method;
import com.github.thxmasj.backend.http.HttpResponse;
import com.github.thxmasj.backend.http.inbox.HttpInbox;
import com.github.thxmasj.backend.http.inbox.HttpInboxRequest;
import java.nio.charset.StandardCharsets;
import java.util.List;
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

  /// The inbox of the application, whose entity types are those to create the state machine with: the requests, and the
  /// greetings they trigger events on. The backoffice reads the entities with them too. It serves an OpenAPI
  /// description of the requests at `GET /openapi.json`, and answers health checks at `GET /health`.
  HttpInbox Inbox = HttpInbox.of(List.of(GreetingRequest)).openApi("/openapi.json", "Hello world").healthCheck("/health");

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
