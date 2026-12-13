package com.github.thxmasj.backend.transport.inbox;

import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.IndexEntityType;
import java.util.UUID;

/// The entities of the application the requests of the inboxes triggered their events on, by the entity id of the
/// request, so that the requests of an entity are found by its entity id, like the outbox requests of an entity
public interface InboxIndex {

  /// The entity of the application an accepted request triggered its event on, indexed by the entity id of the request
  EventType<UUID, UUID> ProcessReferenced = IndexEntityType.referenceEventType(
      "Process referenced",
      UUID.fromString("b8d2f4e6-3a1c-4e7b-9f05-6c8a2d4e1b39")
  );
  /// The entities of the application the requests triggered their events on, by the entity id of the request
  IndexEntityType Index = IndexEntityType.of(
      "RequestIndex",
      UUID.fromString("e1a7c3d9-5b2f-4a86-8c4e-0d9f6b3a7e52"),
      ProcessReferenced
  );
}
