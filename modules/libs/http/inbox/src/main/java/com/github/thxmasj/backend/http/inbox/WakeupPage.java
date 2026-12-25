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
import com.github.thxmasj.backend.core.database.DatabaseWakeup;
import com.github.thxmasj.backend.http.Headers;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpRequest.Method;
import com.github.thxmasj.backend.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;

/// The inbox request answering a browser with a page of the application while the database wakes up, see
/// [HttpInbox#wakeupPage(DatabaseWakeup, Duration, Function)].
///
/// The inbox request is not stored, and has no description. It triggers `Wake-up page requested` on a `WakeupPage`
/// entity, which is not stored either, and which responds with `Wake-up page served`, so that the page needs no
/// database.
final class WakeupPage {

  enum States implements State { Served }

  /// A page is asked for while the database hasn't answered
  static final EventType<Void, Void> PageRequested = EventType.of(
      "Wake-up page requested",
      UUID.fromString("3a7e1c94-5d2b-4f86-9c03-8e6b2d4f1a71")
  );

  /// The response with the page of the application, as HTML
  static final ResponseEventType<String> PageServed = new ResponseEventType<>(
      "Wake-up page served",
      UUID.fromString("3a7e1c94-5d2b-4f86-9c03-8e6b2d4f1a72"),
      DataType.string()
  );

  /// The id of the inbox request serving the page
  static final UUID requestId = UUID.fromString("3a7e1c94-5d2b-4f86-9c03-8e6b2d4f1a73");

  private static final UUID entityTypeId = UUID.fromString("3a7e1c94-5d2b-4f86-9c03-8e6b2d4f1a74");

  private WakeupPage() {}

  /// The inbox request answering a `GET` request accepting `text/html`, as a navigation of a browser does, while the
  /// database hasn't answered, with `503 Service Unavailable` and the page
  ///
  /// @throws IllegalArgumentException if `retryAfter` is less than a second
  static HttpInboxRequest<Void> request(DatabaseWakeup wakeup, Duration retryAfter, Function<Duration, String> page) {
    Objects.requireNonNull(wakeup, "wakeup");
    Objects.requireNonNull(page, "page");
    if (retryAfter.toSeconds() < 1)
      throw new IllegalArgumentException("Retry-After must be at least a second, not " + retryAfter);
    String retryAfterSeconds = String.valueOf(retryAfter.toSeconds());
    EntityType wakeupPage = EntityType.notStored("WakeupPage", entityTypeId, () -> Map.<State, List<TransitionModel<?, ?>>>of(
        Begin, List.of(
            onEvent(PageRequested).to(States.Served)
                .assemble(_ -> page.apply(wakeup.remaining()))
                .trigger(PageServed).with(html -> html).on(HttpInbox.Request).identifiedBy(entityIdFromSession())
                .output()
        ),
        States.Served, List.of()
    ));
    return HttpInboxRequest.matching(r -> !wakeup.isAwake() && r.method() == Method.GET && acceptsHtml(r))
        .noContent()
        .notStored()
        .process(PageRequested, wakeupPage, HttpInboxRequest.newEntity())
        .response(PageServed, c -> new HttpResponse<>(
            503,
            "Service Unavailable",
            Headers.builder()
                .add("Content-Type", "text/html;charset=UTF-8")
                .add("Retry-After", retryAfterSeconds)
                .add("Cache-Control", "no-store")
                .add("X-Correlation-Id", c.correlationId())
                .build(),
            c.input().getBytes(UTF_8)
        ))
        .build("WakeupPageRequest", requestId);
  }

  private static boolean acceptsHtml(HttpRequest<byte[]> request) {
    return request.headerValues("Accept").stream().anyMatch(accept -> accept.contains("text/html"));
  }

}
