package com.github.thxmasj.backend.transport.inbox;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.IdEntityType;
import java.util.UUID;

/// The ids an inbox claims for a message, so that a message is dispatched once, whatever transport it is received
/// with. A message with a message id claims it before it is dispatched, and a rollback claims the id of the message it
/// rolls back. A message or rollback authorized by a credential which may be used once, see
/// [Authorization#authorizedOnce], claims the one-time id of the credential before that, so that the credential is used once, whatever instance of the
/// application receives it. The ids of a message are the events of an entity of [#MessageIds] with the entity id of the
/// message's inbox request, found by the id. They are shared by every inbox and transport of a state machine, so the
/// ids of messages without an authorizer, which have no subject to tell them apart, and the one-time ids must be unique
/// across them all.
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
  /// The one-time id of the credential a message is authorized by
  EventType<String, String> AuthorizationIdClaimed = EventType.of(
      "Authorization id claimed",
      UUID.fromString("5d2e8b47-a1c3-4f96-8e07-b3c9d6a2f418"),
      DataType.string()
  );
  /// Ids of the messages, by their message id and the one-time ids of their credentials
  IdEntityType MessageIds = IdEntityType.of(
      "MessageIds",
      UUID.fromString("3c8e1f5a-7b2d-4e9c-a6f0-8d4b2e7c1a95"),
      MessageIdClaimed,
      RollbackMessageIdClaimed,
      AuthorizationIdClaimed
  );
}
