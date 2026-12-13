package com.github.thxmasj.backend.transport.inbox;

import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.IdEntityType;
import java.util.UUID;

/// The message ids an inbox claims, so that a message is dispatched once, whatever transport it is received with. A
/// message with a message id claims it before it is dispatched, and a rollback claims the id of the message it rolls
/// back. The ids are entities of their own, [#MessageIds], identified by the id. They are shared by every inbox and
/// transport of a state machine, so the ids of messages without an authorizer, which have no subject to tell them apart,
/// must be unique across them all.
public interface InboxMessageIds {

  EventType<MessageId, MessageId> MessageIdClaimed = EventType.of(
      "Message id claimed",
      UUID.fromString("f721bf54-891b-41a0-aa63-5d3cbde52437"),
      new MessageIdDataType()
  );
  EventType<MessageId, MessageId> RollbackMessageIdClaimed = EventType.of(
      "Rollback message id claimed",
      UUID.fromString("58cafda3-1818-4015-8f97-3d9f3bd2856f"),
      new MessageIdDataType()
  );
  /// Ids of the messages, by their message id
  IdEntityType MessageIds = IdEntityType.of(
      "MessageIds",
      UUID.fromString("3c8e1f5a-7b2d-4e9c-a6f0-8d4b2e7c1a95"),
      MessageIdClaimed,
      RollbackMessageIdClaimed
  );
}
