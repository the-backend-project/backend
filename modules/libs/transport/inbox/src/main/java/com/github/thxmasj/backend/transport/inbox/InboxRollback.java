package com.github.thxmasj.backend.transport.inbox;

import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/// How the rollbacks of an inbox request are checked, and normalized before a repeated rollback is compared with the
/// first one
///
/// @param matcher whether a message is a rollback of a request of the inbox request
/// @param checks the checks of a rollback, without routes
/// @param normalizer normalizes a rollback before it is compared
/// @param <M> the message
/// @param <F> the refusal of an unauthorized rollback
public record InboxRollback<M, F>(Predicate<M> matcher, Checks<M, ?, F> checks, UnaryOperator<M> normalizer) {}
