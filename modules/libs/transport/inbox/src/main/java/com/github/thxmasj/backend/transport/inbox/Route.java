package com.github.thxmasj.backend.transport.inbox;

import com.github.thxmasj.backend.core.EntitySelector;
import com.github.thxmasj.backend.core.Validated;
import java.util.function.BiFunction;
import java.util.function.Predicate;

/// A process of an inbox request: the one a message is routed to if its body matches the content, and the entity it
/// triggers its event on, selected from the message and its body
///
/// @param content the predicate on the body choosing the process, or null for any body
/// @param selector selects the entity the process triggers its event on
/// @param <M> the message
/// @param <T> the parsed body
public record Route<M, T>(
    Predicate<T> content,
    BiFunction<M, T, ? extends Validated<? extends EntitySelector>> selector
) {}
