package com.github.thxmasj.backend.transport.inbox;

import com.github.thxmasj.backend.core.EntityType;

/// An inbox request, whose transitions are made of its [RequestDefinition] by [InboxTransitions]. The entity type of
/// every request definition is one. The replies an inbox request gives are triggered on a group including the inbox
/// requests of its transport, so [InboxRouting#checkReplies()] doesn't follow the events triggered on an inbox request
/// of any inbox, whose replies are its own.
public interface InboxRequest extends EntityType {}
