package com.github.thxmasj.backend.transport.inbox;

import com.github.thxmasj.backend.core.EntitySelector;

/// A message routed to an inbox request and found valid by it
///
/// @param message the message as it was received
/// @param body the parsed body of the message
/// @param messageId the id of the message, by which a retried message is recognised, if it has one
/// @param authorizedSubject the subject the message is authorized for, if the inbox request has an authorizer
/// @param processSelector the entity of the application the message triggers an event on
/// @param <M> the message
/// @param <T> the parsed body
public record RoutedRequest<M, T>(
    M message,
    T body,
    MessageId messageId,
    String authorizedSubject,
    EntitySelector processSelector
) {}
