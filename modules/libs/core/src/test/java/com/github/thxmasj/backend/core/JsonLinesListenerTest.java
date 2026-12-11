package com.github.thxmasj.backend.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.thxmasj.backend.core.Listener.Change;
import com.github.thxmasj.backend.core.StateMachine.RejectedEvent;
import com.github.thxmasj.backend.core.database.UnknownEntity;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

public class JsonLinesListenerTest {

  private static final UUID entityId = UUID.fromString("9f0c5a2e-1b3d-4c5e-8f7a-6b5c4d3e2f1a");
  // 12:00:00.123 UTC
  private static final ZonedDateTime timestamp = ZonedDateTime.of(2026, 11, 13, 13, 0, 0, 123_000_000, ZoneId.of("Europe/Oslo"));

  private final List<String> lines = new ArrayList<>();
  private final JsonLinesListener listener = new JsonLinesListener(
      lines::add,
      Clock.fixed(Instant.parse("2026-11-13T12:00:01Z"), ZoneOffset.UTC)
  );

  @Test
  public void anEventIsWrittenAsALineOfJsonWithItsSeverity() {
    listener.changeAccepted("SYS-1234", List.of(change(7, "Attempts exhausted", Severity.Error)));

    assertEquals(
        List.of(
            "{\"time\":\"2026-11-13T12:00:00.123Z\",\"severity\":\"ERROR\","
                + "\"message\":\"Attempts exhausted on Notification 9f0c5a2e-1b3d-4c5e-8f7a-6b5c4d3e2f1a\","
                + "\"entityType\":\"Notification\",\"entityId\":\"9f0c5a2e-1b3d-4c5e-8f7a-6b5c4d3e2f1a\","
                + "\"eventNumber\":7,\"eventType\":\"Attempts exhausted\",\"correlationId\":\"SYS-1234\"}"
        ),
        lines
    );
  }

  @Test
  public void everyEventOfAChangeIsWrittenInTheOrderGiven() {
    listener.changeAccepted("1", List.of(
        change(1, "Request dispatched", Severity.Info),
        change(2, "Timeout expired", Severity.Warning),
        change(3, "Attempts exhausted", Severity.Error),
        change(4, "Money lost", Severity.Critical)
    ));

    assertEquals(List.of("INFO", "WARNING", "ERROR", "CRITICAL"), lines.stream().map(l -> parse(l).get("severity")).toList());
    assertEquals(List.of(1, 2, 3, 4), lines.stream().map(l -> parse(l).get("eventNumber")).toList());
  }

  @Test
  public void delayedEventsAndConditionalTriggersAreNotWritten() {
    Change.Entity entity = new Change.Entity("Notification", entityId);
    listener.changeAccepted("1", List.of(
        new Change(entity, new Change.DelayedEvent(2, "Timeout expired", timestamp.plusSeconds(30))),
        new Change(entity, null)
    ));

    assertEquals(List.of(), lines);
  }

  @Test
  public void aLineBreakInAValueDoesNotBreakTheLine() {
    // The correlation id is taken from a request header
    String correlationId = "1\n{\"severity\":\"CRITICAL\"}";
    listener.changeAccepted(correlationId, List.of(change(1, "Request dispatched", Severity.Info)));

    assertEquals(1, lines.size());
    assertFalse(lines.getFirst().contains("\n"));
    assertEquals(correlationId, parse(lines.getFirst()).get("correlationId"));
  }

  @Test
  public void aFailureToProcessADelayedTriggerIsWrittenAsAnError() {
    listener.processNextDelayedTriggerFailed(new IllegalStateException("No connection"));

    assertEquals(
        List.of(
            "{\"time\":\"2026-11-13T12:00:01Z\",\"severity\":\"ERROR\","
                + "\"message\":\"Processing the next delayed trigger failed: java.lang.IllegalStateException: No connection\"}"
        ),
        lines
    );
  }

  /// The entity waits for an event which doesn't come, so the action's failure is an error, of the entity and action
  @Test
  public void anActionWhichGaveNoOutcomeIsWrittenAsAnError() {
    UUID id = UUID.fromString("2c7e4a1b-8d3f-4e6a-9b2c-5d1e7f3a8b4f");
    listener.actionFailed("SYS-1", Notification, id, "Notify", new IllegalStateException("No outcome"));

    assertEquals(
        List.of(
            "{\"time\":\"2026-11-13T12:00:01Z\",\"severity\":\"ERROR\","
                + "\"message\":\"The action Notify on Notification " + id + " gave no outcome which was stored: java.lang.IllegalStateException: No outcome\","
                + "\"entityType\":\"Notification\",\"entityId\":\"" + id + "\",\"action\":\"Notify\",\"correlationId\":\"SYS-1\"}"
        ),
        lines
    );
  }

  /// An outcome the entity's state rejects is written as the rejection lines write it, without the value of the index
  /// key of an unknown entity, which may be personal data
  @Test
  public void anActionWhoseOutcomeWasRejectedIsWrittenWithoutTheKey() {
    UUID id = UUID.fromString("2c7e4a1b-8d3f-4e6a-9b2c-5d1e7f3a8b4f");
    listener.actionFailed("SYS-1", Notification, id, "Notify",
        new RejectedEvent(Notified, new UnknownEntity(Customer, Email, "alice@example.com")));

    assertEquals(1, lines.size());
    assertFalse(lines.getFirst().contains("alice"), lines.getFirst());
    assertTrue(
        ((String) parse(lines.getFirst()).get("message")).endsWith(
            "gave no outcome which was stored: [Notified] on [Customer]/<no entity id> rejected (UnknownEntity)"
                + " for state [<no current state>]"
        ),
        lines.getFirst()
    );
  }

  private static final EntityType Notification = EntityType.of("Notification", UUID.fromString("2c7e4a1b-8d3f-4e6a-9b2c-5d1e7f3a8b40"), Map::of);
  private static final EntityType Customer = EntityType.of("Customer", UUID.fromString("2c7e4a1b-8d3f-4e6a-9b2c-5d1e7f3a8b41"), Map::of);
  private static final EventType<Void, Void> TimeoutExpired = EventType.of("Timeout expired", UUID.fromString("2c7e4a1b-8d3f-4e6a-9b2c-5d1e7f3a8b42"));
  private static final EventType<Void, Void> Notified = EventType.of("Notified", UUID.fromString("2c7e4a1b-8d3f-4e6a-9b2c-5d1e7f3a8b43"));
  private static final EventType<String, String> Email = EventType.of("Email", UUID.fromString("2c7e4a1b-8d3f-4e6a-9b2c-5d1e7f3a8b44"), DataType.string());

  @Test
  public void aRejectedTriggerIsWrittenAsInfoWithTheReasonAndStateOfTheRejection() {
    UUID rejecting = UUID.fromString("0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d");
    listener.triggerRejected("SYS-1", Notification, entityId, TimeoutExpired,
        new RejectedEvent(Notified, new EventLog(Customer, rejecting, List.of()), EntityType.Begin));

    assertEquals(
        List.of(
            "{\"time\":\"2026-11-13T12:00:01Z\",\"severity\":\"INFO\","
                + "\"message\":\"Timeout expired on Notification 9f0c5a2e-1b3d-4c5e-8f7a-6b5c4d3e2f1a not fired, as it was"
                + " rejected: [Notified] on [Customer]/0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d rejected (InvalidState) for state"
                + " [" + EntityType.Begin.name() + "]\","
                + "\"entityType\":\"Notification\",\"entityId\":\"9f0c5a2e-1b3d-4c5e-8f7a-6b5c4d3e2f1a\","
                + "\"eventType\":\"Timeout expired\",\"correlationId\":\"SYS-1\"}"
        ),
        lines
    );
  }

  /// The value of the index key the entity was looked up by may be personal data
  @Test
  public void aTriggerRejectedAsItsEntityIsUnknownIsWrittenWithoutTheKey() {
    listener.triggerRejected("SYS-1", Notification, entityId, TimeoutExpired,
        new RejectedEvent(Notified, new UnknownEntity(Customer, Email, "alice@example.com")));

    assertEquals(1, lines.size());
    assertFalse(lines.getFirst().contains("alice"), lines.getFirst());
    assertTrue(
        ((String) parse(lines.getFirst()).get("message")).endsWith("[Notified] on [Customer]/<no entity id> rejected (UnknownEntity) for state [<no current state>]"),
        lines.getFirst()
    );
  }

  private static Change change(int eventNumber, String eventType, Severity severity) {
    return new Change(
        new Change.Entity("Notification", entityId),
        new Change.Event(eventNumber, eventType, severity, timestamp)
    );
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> parse(String line) {
    return DataType.objectMapper.readValue(line, Map.class);
  }

}
