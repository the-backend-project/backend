package com.github.thxmasj.backend.transport.inbox;

import com.github.thxmasj.backend.core.TransitionModelBuilder.TransitionContext;
import java.util.function.Function;

/// A reply of the application's own, which it gives by triggering the event type on the request, created from the
/// event's data
///
/// @param <I> the data of the event
/// @param <R> the reply
public record CustomReply<I, R>(ReplyEventType<I, R> eventType, Function<TransitionContext<I>, R> replyCreator) {}
