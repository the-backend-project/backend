package com.github.thxmasj.backend.core;

import java.time.ZonedDateTime;
import java.util.List;
import java.util.UUID;

/// Is told what a state machine does. A listener implements the methods it is interested in; the others do nothing.
/// [JsonLinesListener] is a listener for monitoring.
public interface Listener {

    record Change(
        Entity entity,
        Event event
    ) {
      public record Entity(
          String entityType,
          UUID id
      ) {
        @Override public String toString() {
          return entityType + "[id=" + id + "]";
        }
      }

      public static class Event {

        private final int number;
        private final String type;
        private final Severity severity;
        private final ZonedDateTime timestamp;
        private final boolean stored;

        public Event(int number, String type) {
          this(number, type, Severity.Info, null);
        }

        public Event(int number, String type, Severity severity, ZonedDateTime timestamp) {
          this(number, type, severity, timestamp, true);
        }

        public Event(int number, String type, Severity severity, ZonedDateTime timestamp, boolean stored) {
          this.number = number;
          this.type = type;
          this.severity = severity;
          this.timestamp = timestamp;
          this.stored = stored;
        }

        /// The number of the event in the event log of the entity. An event which is not stored has the number it
        /// would have had, which the next event stored on the entity gets.
        public int number() {return number;}

        /// Whether the event is stored. An event of a type which is not stored, or of an entity of the session only,
        /// is not (see [EventType.NotStored] and [EntityType.NotStored]), so the event log does not have it.
        public boolean stored() {return stored;}

        public String type() {return type;}

        /// The severity declared on the transition which accepted the event
        public Severity severity() {return severity;}

        /// The time of the event, or null for a delayed event, which is yet to happen
        public ZonedDateTime timestamp() {return timestamp;}

      }

      public static class DelayedEvent extends Event {
        private final ZonedDateTime after;

        public DelayedEvent(int number, String type, ZonedDateTime after) {
          super(number, type);
          this.after = after;
        }

        public ZonedDateTime after() {return after;}
      }
    }

    /// The changes of an event are stored. A change is an accepted event, a delayed event, which is a
    /// [Change.DelayedEvent], or a conditional trigger, which has no event. The changes are given in the order they
    /// were calculated, with the accepted events which are not stored too (see [Change.Event#stored()]).
    default void changeAccepted(
        String correlationId,
        List<Change> changes
    ) {}

  default void processNextDelayedTriggerFailed(Throwable t) {}

  /// The transition of the event on the entity failed, so nothing of the change is stored: a function of it, e.g. an
  /// assembler, guard or data adapter, threw an exception, or its transaction was refused when its changes were
  /// stored, e.g. as it would leave two delayed triggers on an entity with the same number, and then the transition is
  /// the first one of the transaction. It is told once, for the transition the exception was thrown in, also if that
  /// one was triggered by another. The exception is passed on to the one who triggered the event.
  default void transitionFailed(
      String correlationId,
      EntityType entityType,
      UUID entityId,
      EventType<?, ?> eventType,
      Throwable failure
  ) {}

  /// An action gave no outcome which was stored, so its entity waits for an event which doesn't come, unless a delayed
  /// trigger moves it on: [Action#failed] threw, returned null or gave an outcome without an event type, as the action
  /// gave no outcome itself, or the processing of the outcome failed, after its retries, e.g. as the state of the
  /// entity rejected the outcome. Not if
  /// the outcome was dropped as another event was stored on the entity first, e.g. a delayed trigger at the action's
  /// timeout, which moved the entity on.
  ///
  /// @param correlationId the correlation id of the event which triggered the action
  /// @param entityType    the entity type of the action's entity
  /// @param entityId      the id of that entity
  /// @param action        the name of the action
  /// @param failure       why no outcome was stored: an [Action.NoOutcomeStored] if `failed` threw, returned null or
  ///                      gave an outcome without an event type or of a type which isn't among the action's
  ///                      outcomes, a [StateMachine.RejectedEvent] if the state of the
  ///                      entity rejected the outcome, or else the failure of processing the outcome as it is, e.g. of
  ///                      its transition or of storing it
  default void actionFailed(
      String correlationId,
      EntityType entityType,
      UUID entityId,
      String action,
      Throwable failure
  ) {}

  /// A delayed or conditional trigger was deleted without its event being stored: the event was rejected by the state
  /// of its entity, or an event its transition triggered was rejected, and the transition doesn't handle the
  /// rejection. That is the choice of the transition model, not a failure, so the trigger isn't fired again, and, as
  /// for any rejection, [#transitionFailed] isn't told.
  ///
  /// @param correlationId the correlation id of the trigger, as it was stored with it
  /// @param entityType    the entity type of the entity the trigger fires its event on
  /// @param entityId      the id of that entity
  /// @param eventType     the type of the trigger's event
  /// @param rejection     the rejection, of the trigger's event or of an event its transition triggered
  default void triggerRejected(
      String correlationId,
      EntityType entityType,
      UUID entityId,
      EventType<?, ?> eventType,
      StateMachine.RejectedEvent rejection
  ) {}
}
