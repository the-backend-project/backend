package com.github.thxmasj.backend.diagram;

import static com.github.thxmasj.backend.core.EntityType.Begin;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.Severity;
import com.github.thxmasj.backend.core.State;
import com.github.thxmasj.backend.core.TransitionModel;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StateDiagramFormatterTest {

  enum States implements State {Accepted, Refused, Waiting, Retrying, Failed}

  static final EventType<Void, Void> Requested = EventType.of("Requested", UUID.randomUUID());
  static final EventType<Void, Void> Accepted = EventType.of("Accepted", UUID.randomUUID());
  static final EventType<Void, Void> Refused = EventType.of("Refused", UUID.randomUUID());
  static final EventType<Void, Void> Withdrawn = EventType.of("Withdrawn", UUID.randomUUID());

  /// A formatter of a request entity type with the transitions
  private static StateDiagramFormatter formatter(Map<State, List<TransitionModel<?, ?>>> transitions) {
    return new StateDiagramFormatter(EntityType.of("Request", UUID.randomUUID(), () -> transitions));
  }

  @Test
  void transitionInSeveralBranchesOfAChoiceIsShownOnce() {
    TransitionModel<Void, Void> refuse = onEvent(Refused).to(States.Refused).output();
    Map<State, List<TransitionModel<?, ?>>> transitions = Map.of(
        Begin, List.of(
            onEvent(Requested).to(States.Accepted).assembleInput()
                .when(_ -> false).then(refuse)
                .when(_ -> true).then(refuse)
                .when(_ -> true).then(onEvent(Withdrawn).to(States.Refused).output())
                .otherwise(onEvent(Accepted).to(States.Accepted).output())
        ),
        States.Accepted, List.of(),
        States.Refused, List.of()
    );
    String diagram = formatter(transitions).format();
    String refusedId = States.Refused.name() + States.Refused.hashCode();
    assertThat(diagram).contains("Choice1 --> " + refusedId + ": Refused\\nWithdrawn\n");
  }

  /// Like the main path of an entity type too large to show in full
  @Test
  void onlyTheStatesGivenAndTheTransitionsAndAlternativesToThemAreShown() {
    Map<State, List<TransitionModel<?, ?>>> transitions = Map.of(
        Begin, List.of(onEvent(Requested).to(States.Waiting).output()),
        States.Waiting, List.of(
            onEvent(Accepted).to(States.Waiting).assembleInput()
                .when(_ -> false).then(onEvent(Refused).to(States.Refused).output())
                .otherwise(onEvent(Accepted).to(States.Accepted).output()),
            onEvent(Withdrawn).to(States.Failed).output()
        ),
        States.Accepted, List.of(),
        States.Refused, List.of(),
        States.Failed, List.of()
    );
    String diagram = formatter(transitions).only(States.Waiting, States.Accepted).format();
    String acceptedId = States.Accepted.name() + States.Accepted.hashCode();
    assertThat(diagram).contains("Choice1 --> " + acceptedId + ": Accepted\n", "state \"Accepted\"")
        .doesNotContain("Refused", "Withdrawn", "Failed");
  }

  /// Like the retry of an outbox request after a timeout or a dropped connection, the choices of several transitions
  /// with the same branches are one choice, with the transitions into it on one arrow and its branches drawn once
  @Test
  void choicesWithTheSameBranchesAreOneChoice() {
    EventType<Void, Void> timedOut = EventType.of("Timed out", UUID.randomUUID());
    EventType<Void, Void> dropped = EventType.of("Dropped", UUID.randomUUID());
    EventType<Void, Void> retried = EventType.of("Retried", UUID.randomUUID());
    EventType<Void, Void> givenUp = EventType.of("Given up", UUID.randomUUID());
    Map<State, List<TransitionModel<?, ?>>> transitions = Map.of(
        Begin, List.of(onEvent(Requested).to(States.Waiting).output()),
        States.Waiting, List.of(
            onEvent(timedOut).to(States.Waiting).assembleInput()
                .when(_ -> true).then(onEvent(retried).to(States.Retrying).output())
                .otherwise(onEvent(givenUp).to(States.Failed).output()),
            onEvent(dropped).to(States.Waiting).assembleInput()
                .when(_ -> true).then(onEvent(retried).to(States.Retrying).output())
                .otherwise(onEvent(givenUp).to(States.Failed).output())
        ),
        States.Retrying, List.of(),
        States.Failed, List.of()
    );
    String diagram = formatter(transitions).format();
    String waitingId = States.Waiting.name() + States.Waiting.hashCode();
    String retryingId = States.Retrying.name() + States.Retrying.hashCode();
    assertThat(diagram).containsOnlyOnce("<<choice>>");
    assertThat(diagram).contains(waitingId + " --> Choice1: Timed out\\nDropped\n");
    assertThat(diagram).containsOnlyOnce("Choice1 --> " + retryingId + ": Retried\n");
  }

  /// Choices whose branches differ, here in the state a branch leads to, are separate choices
  @Test
  void choicesWithOtherBranchesAreSeparateChoices() {
    EventType<Void, Void> timedOut = EventType.of("Timed out", UUID.randomUUID());
    EventType<Void, Void> dropped = EventType.of("Dropped", UUID.randomUUID());
    EventType<Void, Void> retried = EventType.of("Retried", UUID.randomUUID());
    Map<State, List<TransitionModel<?, ?>>> transitions = Map.of(
        Begin, List.of(onEvent(Requested).to(States.Waiting).output()),
        States.Waiting, List.of(
            onEvent(timedOut).to(States.Waiting).assembleInput()
                .when(_ -> true).then(onEvent(retried).to(States.Retrying).output())
                .otherwise(onEvent(Refused).to(States.Failed).output()),
            onEvent(dropped).to(States.Waiting).assembleInput()
                .when(_ -> true).then(onEvent(retried).to(States.Retrying).output())
                .otherwise(onEvent(Refused).to(States.Refused).output())
        ),
        States.Retrying, List.of(),
        States.Failed, List.of(),
        States.Refused, List.of()
    );
    String diagram = formatter(transitions).format();
    String waitingId = States.Waiting.name() + States.Waiting.hashCode();
    assertThat(diagram).contains("state Choice1 <<choice>>", "state Choice2 <<choice>>");
    assertThat(diagram).contains(waitingId + " --> Choice1: Timed out\n", waitingId + " --> Choice2: Dropped\n");
  }

  /// Like the settlement of card payments, which is assigned the acquirer's batch number, or told that it is known
  @Test
  void choiceOfASelfTransitionIsAChoice() {
    Map<State, List<TransitionModel<?, ?>>> transitions = Map.of(
        Begin, List.of(onEvent(Requested).to(States.Waiting).output()),
        States.Waiting, List.of(
            onEvent(Accepted).toSelf().assembleInput()
                .otherwise(onEvent(Refused).toSelf().output(), _ -> null)
        )
    );
    String diagram = formatter(transitions).format();
    String waitingId = States.Waiting.name() + States.Waiting.hashCode();
    assertThat(diagram).contains(
        "state Choice1 <<choice>>\n",
        waitingId + " --> Choice1: Accepted\n",
        "Choice1 --> " + waitingId + ": Refused\n"
    );
  }

  @Test
  void selfTransitionsOfAStateAreStackedOnOneLoop() {
    Map<State, List<TransitionModel<?, ?>>> transitions = Map.of(
        Begin, List.of(onEvent(Requested).to(States.Accepted).output()),
        States.Accepted, List.of(
            onEvent(Refused).toSelf().output(),
            onEvent(Withdrawn).toSelf().output()
        )
    );
    String diagram = formatter(transitions).format();
    String acceptedId = States.Accepted.name() + States.Accepted.hashCode();
    assertThat(diagram).contains(acceptedId + " --> " + acceptedId + ": Refused\\nWithdrawn\n");
  }

  @Test
  void signedDiagramTellsWhatItIsGeneratedFrom(@TempDir Path directory) throws IOException {
    Map<State, List<TransitionModel<?, ?>>> transitions = Map.of(
        Begin, List.of(onEvent(Requested).to(States.Accepted).output()),
        States.Accepted, List.of(onEvent(Withdrawn).to(States.Refused).output()),
        States.Refused, List.of()
    );
    var formatter = formatter(transitions).generatedFrom("com.example.Requests", "1a2b3c4").only(States.Accepted);
    assertThat(formatter.format())
        .contains("right footer generated from com.example.Requests@1a2b3c4\n@enduml")
        .doesNotContain("Withdrawn");
    String svg = Files.readString(formatter.formatToImage(new File(directory.toFile(), "Request.svg")).toPath());
    assertThat(svg).containsPattern("<g class=\"footer\"[^>]*><text [^>]*fill=\"#888\"[^>]*>generated from com.example.Requests@1a2b3c4</text>");
  }

  @Test
  void unsignedDiagramHasNoFooter() {
    Map<State, List<TransitionModel<?, ?>>> transitions = Map.of(
        Begin, List.of(onEvent(Requested).to(States.Accepted).output()),
        States.Accepted, List.of()
    );
    assertThat(formatter(transitions).format()).doesNotContain("footer");
  }

  @Test
  void eventNotStoredIsNamedInItalics(@TempDir Path directory) throws IOException {
    EventType.NotStored<Void, Void> viewed = EventType.notStored("Viewed", UUID.fromString("0e6c4a2f-8b1d-4e37-9f5a-2c7d9b1e3a64"));
    Map<State, List<TransitionModel<?, ?>>> transitions = Map.of(
        Begin, List.of(onEvent(Requested).to(States.Accepted).output()),
        States.Accepted, List.of(onEvent(viewed).toSelf().output())
    );
    var formatter = formatter(transitions);
    assertThat(formatter.format()).contains(": <i>Viewed</i>\n").contains(": Requested\n");
    String svg = Files.readString(formatter.formatToImage(new File(directory.toFile(), "Request.svg")).toPath());
    assertThat(svg).containsPattern("<text [^>]*font-style=\"italic\"[^>]*>Viewed</text>");
  }

  /// None of the events of an entity type which isn't stored are stored, whatever their types
  @Test
  void eventOfAnEntityTypeNotStoredIsNamedInItalics() {
    Map<State, List<TransitionModel<?, ?>>> transitions = Map.of(
        Begin, List.of(onEvent(Requested).to(States.Accepted).output()),
        States.Accepted, List.of()
    );
    var formatter = new StateDiagramFormatter(EntityType.notStored("Request", UUID.fromString("4b8e2d6a-1c9f-4a73-b5e0-d3a7c1f9e286"), () -> transitions));
    assertThat(formatter.format()).contains(": <i>Requested</i>\n");
  }

  @Test
  void eventNameIsColouredAfterTheSeverityOfItsTransition(@TempDir Path directory) throws IOException {
    Map<State, List<TransitionModel<?, ?>>> transitions = Map.of(
        Begin, List.of(
            onEvent(Requested).to(States.Accepted).output(),
            onEvent(Refused).to(States.Refused).severity(Severity.Warning).output()
        ),
        States.Accepted, List.of(onEvent(Withdrawn).to(States.Refused).severity(Severity.Critical).output()),
        States.Refused, List.of()
    );
    var formatter = formatter(transitions);
    assertThat(formatter.format())
        .contains(": Requested\n")
        .contains(": <color:#7A5200><b>\u26a0 Refused</b></color>\n")
        .contains(": <color:#B00000><b>\u203c Withdrawn</b></color>\n");
    String svg = Files.readString(formatter.formatToImage(new File(directory.toFile(), "Request.svg")).toPath());
    assertThat(svg)
        .containsPattern("<text [^>]*fill=\"#000\"[^>]*>Requested</text>")
        .containsPattern("<text [^>]*fill=\"#7A5200\"[^>]*font-weight=\"700\">\u26a0 Refused</text>")
        .containsPattern("<text [^>]*fill=\"#B00000\"[^>]*font-weight=\"700\">\u203c Withdrawn</text>")
        .contains("g.link text[fill=\"#7A5200\"]{fill:#F2C94C}")
        .doesNotContain("Warning", "Critical");
  }

}
