package com.github.thxmasj.backend.transport.inbox;

/// The id of a credential which may be used once, see [Authorization#authorizedOnce]
///
/// @param id     the id, which the inbox claims
/// @param reused the refusal of a message whose id was claimed before
/// @param <F> the refusal
record OneTimeId<F>(String id, F reused) {}
