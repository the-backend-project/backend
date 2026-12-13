package com.github.thxmasj.backend.transport.inbox;

import com.github.thxmasj.backend.core.EntityTypeGroup;

/// What a transport gives the transitions of its inbox requests: their event types, the routing they reply to, the
/// replies, and the reason given the application when a request is rolled back
///
/// @param eventTypes the event types of the inbox requests, made once by the transport
/// @param routing the group of the routing of the inboxes of the transport, which an inbox request gives its reply by
///                triggering [InboxEventTypes#responseCreated()] on, identified by the session
/// @param replies creates the replies
/// @param rollbackReason the reason of the rollback of the events a request caused on the application, e.g.
///                       `HTTP request`
/// @param <M> the message
/// @param <R> the reply
/// @param <F> the refusal
public record InboxTransport<M, R, F>(
    InboxEventTypes<M, R, F> eventTypes,
    EntityTypeGroup routing,
    Replies<R, F> replies,
    String rollbackReason
) {}
