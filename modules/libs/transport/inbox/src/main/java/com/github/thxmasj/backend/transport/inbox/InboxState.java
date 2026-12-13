package com.github.thxmasj.backend.transport.inbox;

import com.github.thxmasj.backend.core.State;

/// The states of the requests of an inbox and of the routing to them, whatever transport receives them
public enum InboxState implements State {
  Routed,
  Completed,
  Rejected,
  RollingBack,
  RolledBack,
  Dispatched,
  RejectedRollbackFromCompleted,
  RejectedRollbackFromDispatched
}
