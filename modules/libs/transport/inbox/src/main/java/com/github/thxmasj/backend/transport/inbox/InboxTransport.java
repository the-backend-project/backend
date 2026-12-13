package com.github.thxmasj.backend.transport.inbox;

/// What a transport gives the transitions of its inbox requests: their event types, the replies, and the reason given the application when a request is rolled back
///
/// @param eventTypes the event types of the inbox requests, made once by the transport
/// @param replies creates the replies
/// @param rollbackReason the reason of the rollback of the events a request caused on the application, e.g.
///                       `HTTP request`
/// @param <M> the message
/// @param <R> the reply
/// @param <F> the refusal
public record InboxTransport<M, R, F>(
    InboxEventTypes<M, R, F> eventTypes,
    Replies<R, F> replies,
    String rollbackReason
) {}
