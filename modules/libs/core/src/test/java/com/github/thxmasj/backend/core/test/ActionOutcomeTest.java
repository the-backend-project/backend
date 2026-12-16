package com.github.thxmasj.backend.core.test;

import static com.github.thxmasj.backend.core.EntityType.Begin;
import static com.github.thxmasj.backend.core.EventTrigger.trigger;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.github.thxmasj.backend.core.Action;
import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.Event;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.InputEvent;
import com.github.thxmasj.backend.core.State;
import com.github.thxmasj.backend.core.StateMachine;
import com.github.thxmasj.backend.core.TransitionModel;
import com.github.thxmasj.backend.core.Listener;
import com.github.thxmasj.backend.core.StateMachine.RejectedEvent;
import com.github.thxmasj.backend.core.Action.NoOutcomeStored;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

/// Every action gives its entity exactly one outcome within its timeout: what it gives itself, or else the outcome of
/// [Action#failed], if it fails, completes empty or doesn't give one in time
@Tag("database")
public class ActionOutcomeTest {

  enum States implements State { Waiting, Done }

  /// Its data is how the action is to behave
  static EventType<String, String> Requested = EventType.of("Requested", UUID.fromString("7d9f1b3d-5f7b-4d9f-8b1d-3f5b7d9f1b10"), DataType.string());
  /// Runs the action whose failed fails
  static EventType<String, String> Broken = EventType.of("Broken", UUID.fromString("c24e6a8c-0e2a-4c4e-9a6c-8e0a2c4e6a65"), DataType.string());
  /// Runs the action whose timeout passes
  static EventType<String, String> Stalled = EventType.of("Stalled", UUID.fromString("b13d5f7b-9d1f-4b3d-8f5b-7d9f1b3d5f54"), DataType.string());
  static EventType<String, String> Answered = EventType.of("Answered", UUID.fromString("8e0a2c4e-6a8c-4e0a-9c2e-4a6c8e0a2c21"), DataType.string());
  /// An outcome which the state the action leaves its entity in doesn't accept
  static EventType<String, String> Unhandled = EventType.of("Unhandled", UUID.fromString("5e7a9c1e-3a5c-4e7a-9c1e-3a5c7e9a1c76"), DataType.string());
  /// The outcome of [Action#failed], whose data is the simple name of the failure's class
  static EventType<String, String> Unanswered = EventType.of("Unanswered", UUID.fromString("9f1b3d5f-7b9d-4f1b-8d3f-5b7d9f1b3d32"), DataType.string());

  /// With a timeout long enough to be run however long the transaction of its event takes to be stored
  static Action<String> asking = action("Asking", Duration.ofSeconds(30));
  /// With a timeout which passes in the test, whether it passes before the action is run or while it runs, as the
  /// action never answers
  static Action<String> stalling = action("Stalling", Duration.ofSeconds(1));
  /// Fails, and so does its failed
  static Action<String> breaking = new Action<>() {
    @Override public String name() {return "Breaking";}
    @Override public List<EventType<?, ?>> outcomes() {return List.of();}
    @Override public Duration timeout() {return Duration.ofSeconds(30);}
    @Override public Mono<InputEvent<?>> execute(String data, Duration timeLeft) {
      return Mono.error(new IllegalStateException("No line"));
    }
    @Override public InputEvent<?> failed(Throwable failure) {throw new IllegalStateException("No outcome for " + failure);}
  };

  private static Action<String> action(String name, Duration timeout) {
    return new Action<>() {
      @Override public String name() {return name;}
      @Override public List<EventType<?, ?>> outcomes() {return List.of(Answered, Unhandled, Unanswered);}
      @Override public Duration timeout() {return timeout;}
      @Override public Mono<InputEvent<?>> execute(String behaviour, Duration timeLeft) {
        return switch (behaviour) {
          case "answer" -> Mono.just(new InputEvent<>(Answered, "yes"));
          case "unhandled" -> Mono.just(new InputEvent<>(Unhandled, "no"));
          case "fail" -> Mono.error(new IllegalStateException("No line"));
          case "empty" -> Mono.empty();
          default -> Mono.never();
        };
      }
      /// A timeout as such, whether the action was cut off or not run, as the test can't tell which it will be
      @Override public InputEvent<?> failed(Throwable failure) {
        return new InputEvent<>(Unanswered, failure instanceof TimeoutException ? "TimeoutException" : failure.getClass().getSimpleName());
      }
    };
  }

  static EntityType Question = EntityType.of("Question", UUID.fromString("a02c4e6a-8c0e-4a2c-9e4a-6c8e0a2c4e43"), () -> Map.<State, List<TransitionModel<?, ?>>>of(
      Begin, List.of(
          onEvent(Requested).to(States.Waiting).assembleInput().trigger(asking).with(d -> d).output(d -> d),
          onEvent(Stalled).to(States.Waiting).assembleInput().trigger(stalling).with(d -> d).output(d -> d),
          onEvent(Broken).to(States.Waiting).assembleInput().trigger(breaking).with(d -> d).output(d -> d)
      ),
      States.Waiting, List.of(
          onEvent(Answered).to(States.Done).assembleInput().output(d -> d),
          onEvent(Unanswered).to(States.Done).assembleInput().output(d -> d)
      ),
      States.Done, List.of()
  ));

  /// The failures of the actions which gave no outcome which was stored, by the id of the entity
  private static final Map<UUID, CompletableFuture<Throwable>> actionFailures = new ConcurrentHashMap<>();

  private static final StateMachine machine = Init.stateMachine(
      UUID.randomUUID().toString(),
      List.of(Question),
      Clock.systemUTC(),
      new Listener() {
        @Override
        public void actionFailed(String correlationId, EntityType entityType, UUID entityId, String action, Throwable failure) {
          actionFailures.computeIfAbsent(entityId, _ -> new CompletableFuture<>()).complete(failure);
        }
      }
  );

  /// No outcome is stored, so the entity waits for an event which doesn't come, which the listener is told, as no one
  /// else waits for the failure
  @Test
  public void listenerIsToldOfAnActionWhoseFailedFails() throws Exception {
    UUID id = machine.onEvent(trigger(Broken, Question), "").blockFirst(Duration.ofSeconds(20)).entityId();
    Throwable failure = actionFailures.computeIfAbsent(id, _ -> new CompletableFuture<>()).get(10, TimeUnit.SECONDS);
    assertEquals(NoOutcomeStored.class, failure.getClass());
    assertEquals("No outcome for java.lang.IllegalStateException: No line", failure.getCause().getMessage());
  }

  /// An outcome which the entity's state rejects isn't stored, which the listener is told, as no one else waits for it
  @Test
  public void listenerIsToldOfAnOutcomeWhichIsRejected() throws Exception {
    UUID id = machine.onEvent(trigger(Requested, Question), "unhandled").blockFirst(Duration.ofSeconds(20)).entityId();
    Throwable failure = actionFailures.computeIfAbsent(id, _ -> new CompletableFuture<>()).get(20, TimeUnit.SECONDS);
    assertEquals(RejectedEvent.class, failure.getClass());
  }

  @Test
  public void outcomeOfTheActionIsItsOwn() {
    assertOutcome(Answered, "yes", "answer");
  }

  @Test
  public void actionWhichFailsGivesTheOutcomeOfItsFailure() {
    assertOutcome(Unanswered, "IllegalStateException", "fail");
  }

  @Test
  public void actionWhichCompletesEmptyGivesTheOutcomeOfItsFailure() {
    assertOutcome(Unanswered, "NoOutcome", "empty");
  }

  @Test
  public void actionWhoseTimeoutPassesGivesTheOutcomeOfItsFailure() {
    assertOutcome(Stalled, Unanswered, "TimeoutException", "never");
  }

  /// The caller of the request gets its event and then the outcome's
  private static void assertOutcome(EventType<?, ?> eventType, String data, String behaviour) {
    assertOutcome(Requested, eventType, data, behaviour);
  }

  private static void assertOutcome(EventType<String, String> request, EventType<?, ?> eventType, String data, String behaviour) {
    List<Event<?>> events = machine.onEvent(trigger(request, Question), behaviour).take(2).collectList().block(Duration.ofSeconds(20));
    Event<?> outcome = events.get(1);
    assertEquals(eventType, outcome.type());
    assertEquals(data, outcome.getUnmarshalledData());
  }

}
