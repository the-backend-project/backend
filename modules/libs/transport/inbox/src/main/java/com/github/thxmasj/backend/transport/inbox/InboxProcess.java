package com.github.thxmasj.backend.transport.inbox;

import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EventType;
import java.util.function.Function;

/// The event an inbox request triggers on the application for a request routed to the process
///
/// @param description describes the content predicate choosing the process, in diagrams, or null if it has none
/// @param eventType the event type triggered
/// @param entityType the entity type of the entity the event is triggered on
/// @param input creates the data of the event from the request
/// @param <M> the message
/// @param <T> the parsed body
/// @param <U> the data of the event
public record InboxProcess<M, T, U>(
    String description,
    EventType<U, ?> eventType,
    EntityType entityType,
    Function<RoutedRequest<M, T>, U> input
) {}
