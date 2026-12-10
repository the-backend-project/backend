package com.github.thxmasj.backend.helloworld;

import static com.github.thxmasj.backend.core.EntityType.Begin;
import static com.github.thxmasj.backend.core.EntitySelector.entityIdFromSession;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static com.github.thxmasj.backend.http.inbox.HttpInbox.Request;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.State;
import com.github.thxmasj.backend.core.TransitionModel;
import com.github.thxmasj.backend.http.inbox.ResponseEventType;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/// A greeting is an entity which is created when someone asks for one. Its creation answers the request that created
/// it with the id of the greeting, whatever API the request came through: the API routes its requests to the greetings
/// and makes its responses of the answers.
public interface Greetings {

  EntityType Greeting = EntityType.of("Greeting", UUID.fromString("8a4c1d36-4f0e-4b8e-9a47-2f5f0c0b6d11"), Greetings::transitions);

  enum States implements State {
    Greeted
  }

  EventType<Void, Void> GreetingRequested = EventType.of("Greeting requested", UUID.fromString("0b7f8f43-37a3-4f26-9a5c-6f3ad6f1c2a4"));

  ResponseEventType<String> GreetingResponseCreated = new ResponseEventType<>(
      "Greeting response created",
      UUID.fromString("d2c9b8f1-6a0e-4a43-8f8e-1c0f6e3b7a52"),
      DataType.string()
  );

  private static Map<State, List<TransitionModel<?, ?>>> transitions() {
    return Map.of(
        Begin, List.of(
            onEvent(GreetingRequested).to(States.Greeted)
                .assemble(c -> c.log().entityId().toString())
                .trigger(GreetingResponseCreated).with(id -> id).on(Request).identifiedBy(entityIdFromSession())
                .output()
        ),
        States.Greeted, List.of()
    );
  }

}
