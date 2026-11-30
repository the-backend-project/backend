package com.github.thxmasj.backend.backoffice;

import static com.github.thxmasj.backend.core.EntitySelector.entityIdFromSession;
import static com.github.thxmasj.backend.core.EntitySelector.newEntityId;
import static com.github.thxmasj.backend.core.EntityType.Begin;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.thxmasj.backend.core.Action;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.Event;
import com.github.thxmasj.backend.core.EventLog;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.InputEvent;
import com.github.thxmasj.backend.core.Replay;
import com.github.thxmasj.backend.core.Severity;
import com.github.thxmasj.backend.core.State;
import com.github.thxmasj.backend.core.TransitionModel;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

class SequenceDiagramTest {

  enum States implements State {Waiting, Answered, Placed, Sent}

  static final EventType<Void, Void> Received = EventType.of("Received <it>", UUID.randomUUID());
  static final EventType<Void, Void> Answered = EventType.of("Answered", UUID.randomUUID());
  static final EventType<Void, Void> Placed = EventType.of("Placed", UUID.randomUUID());
  static final EventType<Void, Void> Replied = EventType.of("Replied", UUID.randomUUID());

  static final Action<Void> Notify = new Action<>() {
    @Override public String name() {return "Notify";}
    @Override public Mono<InputEvent<?>> execute(Void data) {return Mono.just(new InputEvent<>(Replied, null));}
  };

  static final EntityType Order = EntityType.of("Order", UUID.randomUUID(), () -> Map.of(
      Begin, List.<TransitionModel<?, ?>>of(
          onEvent(Placed).to(States.Placed).assembleInput()
              .trigger(Answered).on(SequenceDiagramTest.Request).identifiedBy(entityIdFromSession())
              .trigger(Notify).with(_ -> null)
              .output()
      ),
      States.Placed, List.<TransitionModel<?, ?>>of(onEvent(Replied).to(States.Sent).severity(Severity.Warning).output()),
      States.Sent, List.of()
  ));

  static final EntityType Request = EntityType.of("Request", UUID.randomUUID(), () -> Map.of(
      Begin, List.<TransitionModel<?, ?>>of(
          onEvent(Received).to(States.Waiting).trigger(Placed).on(Order).identifiedBy(newEntityId()).output()
      ),
      States.Waiting, List.<TransitionModel<?, ?>>of(onEvent(Answered).to(States.Answered).output()),
      States.Answered, List.of()
  ));

  private static final ZonedDateTime time = ZonedDateTime.of(2026, 11, 26, 12, 0, 0, 0, ZoneOffset.UTC);

  @Test
  void drawsTheLifelinesTransactionsTriggersAndActions() {
    UUID orderId = UUID.randomUUID();
    UUID requestId = UUID.randomUUID();
    EventLog order = new EventLog(Order, orderId, List.of(
        new Event<>(orderId, 1, Placed, time),
        new Event<>(orderId, 2, Replied, time.plusSeconds(1))
    ));
    EventLog request = new EventLog(Request, requestId, List.of(
        new Event<>(requestId, 1, Received, time),
        new Event<>(requestId, 2, Answered, time)
    ));
    String svg = SequenceDiagram.svg(Replay.of(order, List.of(request)));

    assertThat(svg).startsWith("<svg class=\"sequence\"").endsWith("</svg>\n");
    // The request comes first, as the first message between two lifelines is from it to the order
    assertThat(svg.indexOf(">Request</text>")).isLessThan(svg.indexOf(">Order</text>"));
    assertThat(svg).contains(">Notify</text>");
    assertThat(svg).contains("Transaction 1 · session 1 · 2026-11-26 12:00:00.000", "Transaction 2 · session 1 · 2026-11-26 12:00:01.000");
    // Names are escaped
    assertThat(svg).contains("1. Received &lt;it&gt;").doesNotContain("<it>");
    assertThat(svg).contains(">1. Placed</text>", ">2. Answered</text>", "⚡ Notify");
    // The outcome of the action comes back from its lifeline, in the colour of its severity
    assertThat(svg).contains("class=\"label warning\"", ">2. Replied</text>");
    assertThat(Pattern.compile("class=\"message async\"").matcher(svg).results().count()).isEqualTo(1);
    assertThat(Pattern.compile("<rect class=\"band\"").matcher(svg).results().count()).isEqualTo(2);
    assertThat(svg).doesNotContain("style=");
  }

}
