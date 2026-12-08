package com.github.thxmasj.backend.core;

import com.github.thxmasj.backend.core.EventType.Rollback;

/// A reverse model a rollback runs, for an event it rolls back
///
/// @param eventNumber the number of the event rolled back
/// @param model       the reverse model of the event's transition
record Reversal(int eventNumber, TransitionModel<Rollback.Data, Rollback.Data> model) {}
