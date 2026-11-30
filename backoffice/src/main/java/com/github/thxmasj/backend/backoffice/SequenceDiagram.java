package com.github.thxmasj.backend.backoffice;

import static com.github.thxmasj.backend.backoffice.Pages.escape;

import com.github.thxmasj.backend.core.Action;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EntityTypeGroup;
import com.github.thxmasj.backend.core.EventLog;
import com.github.thxmasj.backend.core.EventTrigger;
import com.github.thxmasj.backend.core.IdEntityType;
import com.github.thxmasj.backend.core.IndexEntityType;
import com.github.thxmasj.backend.core.Replay;
import com.github.thxmasj.backend.core.Replay.Step;
import com.github.thxmasj.backend.core.Replay.Triggered;
import com.github.thxmasj.backend.core.Severity;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/// A sequence diagram of a [Replay] as SVG, drawn by the backoffice itself, as the diagram module, and so PlantUML, is
/// never a dependency of the libraries or apps. A sequence diagram needs no layout engine: the lifelines are columns
/// and the messages rows, so only the widths of the texts need to be known, which are estimated from their lengths, as
/// a native image has no fonts to measure them with.
///
/// It draws what the `SequenceDiagramFormatter` of the diagram module draws: a lifeline for each entity whose log is
/// replayed, for each entity type of the deduced steps and triggers, and for each action. The steps of a transaction are
/// in a band named with its number, its session and its timestamp, and the actions run after it follow the band. An
/// event no step triggered arrives from the left edge. Triggers are solid arrows, and conditional triggers and actions
/// dashed ones, as they fire later. Deduced steps are in italics, events rolled back struck through, the triggers of a
/// rollback in the colour of a reversal and events in the colour of their severity. Events triggered on id and index
/// entities are left out. The colours are classes of the stylesheet, so they follow its dark scheme, and the
/// Content-Security-Policy, which forbids inline styles, allows them.
final class SequenceDiagram {

  /// The most steps drawn, as a diagram of more would be too long to read
  static final int maxSteps = 500;

  private static final int charWidth = 7;
  private static final int padding = 12;
  private static final int headerHeight = 34;
  private static final int rowHeight = 26;
  private static final int bandHeaderHeight = 24;
  private static final int bandFooterHeight = 10;
  private static final int selfWidth = 24;

  private SequenceDiagram() {}

  private enum Kind { Sync, Async }

  /// A row of the diagram: a message, or the start or end of the band of a transaction
  private sealed interface Row {}

  /// A message from one lifeline to another, or from the left edge if `from` is null
  ///
  /// @param classes the classes of its text
  private record Message(String from, String to, String text, Kind kind, String classes) implements Row {}

  private record BandStart(String label) implements Row {}

  private record BandEnd() implements Row {}

  /// The diagram of the replay as SVG
  static String svg(Replay replay) {
    Participants participants = new Participants(replay.logs(), replay.steps());
    List<Row> rows = new ArrayList<>();
    List<Step> roots = replay.roots();
    for (int i = 0; i < roots.size(); ) {
      Step first = roots.get(i);
      int transaction = first.transaction();
      rows.add(new BandStart(String.format(
          "Transaction %d · session %d · %s", transaction, first.session(), Pages.timeFormat.format(first.event().timestamp())
      )));
      List<Row> actions = new ArrayList<>();
      for (; i < roots.size() && roots.get(i).transaction() == transaction; i++) {
        Step root = roots.get(i);
        String from = root.outcomeOf().map(step -> participants.action(step, actionOf(step, root))).orElse(null);
        step(root, from, participants, rows, actions);
      }
      rows.add(new BandEnd());
      rows.addAll(actions);
    }
    return draw(participants, rows);
  }

  /// Adds the message of the step, from the lifeline or the left edge if it is null, and the steps and events it
  /// triggered, and its actions to those run after the transaction
  private static void step(Step step, String from, Participants participants, List<Row> rows, List<Row> actions) {
    String entity = participants.of(step.log());
    String name = step.event().type().name();
    var classes = new ArrayList<String>();
    Severity severity = step.transition().severity();
    if (severity != null && severity != Severity.Info)
      classes.add(severity.name().toLowerCase(Locale.ROOT));
    if (step.isRolledBack())
      classes.add("rolled-back");
    if (step.isDeduced())
      classes.add("deduced");
    // A deduced step is never stored, so it has no event number
    String text = step.isDeduced() ? name : step.event().eventNumber() + ". " + name;
    rows.add(new Message(from != null ? participants.message(from, entity) : null, entity, text, Kind.Sync, String.join(" ", classes)));
    for (Triggered triggered : step.triggered()) {
      if (triggered.step().isPresent()) {
        step(triggered.step().get(), entity, participants, rows, actions);
        continue;
      }
      EventTrigger<?, ?, ?> trigger = triggered.trigger();
      if (trigger.entityType() instanceof IdEntityType || trigger.entityType() instanceof IndexEntityType)
        continue;
      String to = participants.of(trigger.entityType());
      rows.add(new Message(
          participants.message(entity, to),
          to,
          trigger.eventType().name(),
          trigger instanceof EventTrigger.Conditional<?, ?, ?> ? Kind.Async : Kind.Sync,
          triggered.reversal() ? "reversal" : ""
      ));
    }
    step.performed().forEach(performed -> {
      String action = participants.action(step, performed.action());
      actions.add(new Message(participants.message(entity, action), action, "⚡ " + performed.action().name(), Kind.Async, "action"));
    });
  }

  /// The action of the step whose outcome is the other step
  private static Action<?> actionOf(Step step, Step outcome) {
    return step.performed().stream()
        .filter(performed -> performed.outcome().orElse(null) == outcome)
        .findFirst()
        .orElseThrow()
        .action();
  }

  private static int width(String text) {
    return text.length() * charWidth;
  }

  /// Lays the rows out, with the lifelines as far apart as the texts between them need
  private static String draw(Participants participants, List<Row> rows) {
    List<String> lifelines = participants.ordered();
    Map<String, Integer> column = new LinkedHashMap<>();
    for (String alias : lifelines)
      column.put(alias, column.size());
    int n = lifelines.size();
    int[] half = new int[n];
    for (int i = 0; i < n; i++)
      half[i] = (width(participants.name(lifelines.get(i))) + 2 * padding) / 2;
    // The distances between neighbouring lifelines, widened until the text of every message between two fits
    int[] gap = new int[Math.max(0, n - 1)];
    for (int i = 0; i < gap.length; i++)
      gap[i] = half[i] + half[i + 1] + padding;
    for (Row row : rows) {
      if (row instanceof Message m && m.from() != null && !m.from().equals(m.to())) {
        int a = Math.min(column.get(m.from()), column.get(m.to()));
        int b = Math.max(column.get(m.from()), column.get(m.to()));
        int need = width(m.text()) + 2 * padding;
        int have = 0;
        for (int i = a; i < b; i++)
          have += gap[i];
        if (have < need) {
          int extra = (need - have + (b - a) - 1) / (b - a);
          for (int i = a; i < b; i++)
            gap[i] += extra;
        }
      }
    }
    int[] x = new int[n];
    int left = n > 0 ? half[0] + padding : padding;
    // Messages from the left edge need room for their text before their lifeline
    for (Row row : rows) {
      if (row instanceof Message m && m.from() == null) {
        int offset = 0;
        for (int i = 0; i < column.get(m.to()); i++)
          offset += gap[i];
        left = Math.max(left, width(m.text()) + 2 * padding - offset);
      }
    }
    for (int i = 0; i < n; i++)
      x[i] = i == 0 ? left : x[i - 1] + gap[i - 1];
    int right = n > 0 ? x[n - 1] + half[n - 1] + padding : 2 * padding;
    for (Row row : rows) {
      if (row instanceof Message m && m.to().equals(m.from()))
        right = Math.max(right, x[column.get(m.to())] + selfWidth + padding / 2 + width(m.text()) + padding);
      if (row instanceof BandStart band)
        right = Math.max(right, width(band.label()) + 2 * padding);
    }
    int height = headerHeight + padding;
    for (Row row : rows) {
      height += switch (row) {
        case Message m when m.to().equals(m.from()) -> rowHeight + 10;
        case Message _ -> rowHeight;
        case BandStart _ -> bandHeaderHeight;
        case BandEnd _ -> bandFooterHeight;
      };
    }
    height += padding;

    var svg = new StringBuilder();
    svg.append(String.format(
        "<svg class=\"sequence\" xmlns=\"http://www.w3.org/2000/svg\" width=\"%d\" height=\"%d\" viewBox=\"0 0 %d %d\" role=\"img\" aria-label=\"Sequence diagram\">\n",
        right, height, right, height
    ));
    svg.append("""
        <defs>
        <marker id="sync" viewBox="0 0 10 10" refX="10" refY="5" markerWidth="8" markerHeight="8" orient="auto-start-reverse"><path class="head" d="M0,0 L10,5 L0,10 z"/></marker>
        <marker id="async" viewBox="0 0 10 10" refX="10" refY="5" markerWidth="8" markerHeight="8" orient="auto-start-reverse"><path class="open" d="M0,0 L10,5 L0,10"/></marker>
        </defs>
        """);
    // The bands are drawn first, behind the lifelines, which are drawn behind the messages
    var bands = new StringBuilder();
    var body = new StringBuilder();
    int y = headerHeight + padding;
    int bandTop = 0;
    for (Row row : rows) {
      switch (row) {
        case BandStart band -> {
          bandTop = y;
          body.append(String.format("<text class=\"band\" x=\"%d\" y=\"%d\">%s</text>\n", padding / 2 + 6, y + 16, escape(band.label())));
          y += bandHeaderHeight;
        }
        case BandEnd _ -> {
          y += bandFooterHeight;
          bands.append(String.format("<rect class=\"band\" x=\"%d\" y=\"%d\" width=\"%d\" height=\"%d\" rx=\"4\"/>\n", padding / 2, bandTop, right - padding, y - bandTop));
        }
        case Message m when m.to().equals(m.from()) -> {
          int cx = x[column.get(m.to())];
          int top = y + 14;
          body.append(String.format(
              "<path class=\"%s\" d=\"M%d,%d h%d v%d h%d\" marker-end=\"url(#%s)\"/>\n",
              lineClass(m), cx, top, selfWidth, 10, -selfWidth, marker(m)
          ));
          body.append(text(m, cx + selfWidth + padding / 2, top + 4, "start"));
          y += rowHeight + 10;
        }
        case Message m -> {
          int to = x[column.get(m.to())];
          int from = m.from() != null ? x[column.get(m.from())] : 0;
          int line = y + 18;
          body.append(String.format(
              "<line class=\"%s\" x1=\"%d\" y1=\"%d\" x2=\"%d\" y2=\"%d\" marker-end=\"url(#%s)\"/>\n",
              lineClass(m), from, line, to, line, marker(m)
          ));
          body.append(text(m, (from + to) / 2, line - 5, "middle"));
          y += rowHeight;
        }
      }
    }
    svg.append(bands);
    for (int i = 0; i < n; i++) {
      String alias = lifelines.get(i);
      svg.append(String.format(
          "<line class=\"lifeline\" x1=\"%d\" y1=\"%d\" x2=\"%d\" y2=\"%d\"/>\n", x[i], headerHeight, x[i], height - padding
      ));
      svg.append(String.format(
          "<rect class=\"participant\" x=\"%d\" y=\"%d\" width=\"%d\" height=\"%d\" rx=\"3\"/>\n",
          x[i] - half[i], 4, 2 * half[i], headerHeight - 8
      ));
      svg.append(String.format(
          "<text class=\"participant\" x=\"%d\" y=\"%d\" text-anchor=\"middle\">%s</text>\n", x[i], headerHeight / 2 + 5, escape(participants.name(alias))
      ));
    }
    return svg.append(body).append("</svg>\n").toString();
  }

  private static String lineClass(Message m) {
    return m.kind() == Kind.Async ? "message async" : "message";
  }

  private static String marker(Message m) {
    return m.kind() == Kind.Async ? "async" : "sync";
  }

  private static String text(Message m, int x, int y, String anchor) {
    return String.format(
        "<text class=\"%s\" x=\"%d\" y=\"%d\" text-anchor=\"%s\">%s</text>\n",
        ("label " + m.classes()).trim(), x, y, anchor, escape(m.text())
    );
  }

  /// The lifelines of the diagram: those of the entities of the logs, of the entity types of the deduced steps, of the
  /// other entity types events are triggered on, and of the actions. They are in the order of the first message between
  /// two lifelines they take part in, so that the diagram reads from left to right, as in the diagram module, and those
  /// with no messages between them come last.
  private static final class Participants {

    /// The names of the lifelines by their aliases
    private final Map<String, String> names = new LinkedHashMap<>();
    private final Set<String> ordered = new LinkedHashSet<>();
    private final Map<EventLog, String> logs = new IdentityHashMap<>();
    private final Map<String, String> entityTypes = new LinkedHashMap<>();
    /// The lifelines of the actions, by the lifeline of the entity running them and their names
    private final Map<String, String> actions = new LinkedHashMap<>();
    /// The lifelines of the entities running an action, by its name
    private final Map<String, Set<String>> runners = new LinkedHashMap<>();

    /// The logs of the deduced steps have no entity ids, and the entities of an entity type of them have one lifeline,
    /// of the entity type, as nothing tells them apart
    Participants(List<EventLog> logs, List<Step> steps) {
      for (EventLog log : logs) {
        if (log.entityId() == null) {
          this.logs.put(log, entityType(log.entityType().name()));
          continue;
        }
        String alias = "P" + (names.size() + 1);
        long sameEntityType = logs.stream().filter(l -> l.entityId() != null && l.entityType().equals(log.entityType())).count();
        // Entities of the same entity type are told apart by the start of their entity ids
        names.put(alias, sameEntityType > 1
            ? log.entityType().name() + " " + log.entityId().toString().substring(0, 8)
            : log.entityType().name());
        this.logs.put(log, alias);
      }
      for (Step step : steps)
        step.performed().forEach(p -> runners.computeIfAbsent(p.action().name(), _ -> new LinkedHashSet<>()).add(of(step.log())));
    }

    /// The lifeline of an action run by the entity of the step: one for each entity and name, named after the action,
    /// and the entity's lifeline if several run an action of the name
    String action(Step step, Action<?> action) {
      String entity = of(step.log());
      return actions.computeIfAbsent(entity + "/" + action.name(), _ -> {
        String alias = "A" + (actions.size() + 1);
        names.put(alias, runners.getOrDefault(action.name(), Set.of()).size() > 1
            ? action.name() + " (" + names.get(entity) + ")"
            : action.name());
        return alias;
      });
    }

    private String entityType(String name) {
      return entityTypes.computeIfAbsent(name, _ -> {
        String alias = "P" + (names.size() + 1);
        names.put(alias, name);
        return alias;
      });
    }

    String of(EventLog log) {
      return logs.get(log);
    }

    /// The lifeline of an entity type triggered on: of the entity of the logs if there is one entity of it, or a group
    /// of it, and else one of the entity type, which is unknown for a trigger on an entity type selected when the
    /// trigger fires
    String of(EntityType entityType) {
      if (entityType != null) {
        List<String> entities = logs.entrySet().stream()
            .filter(e -> EntityTypeGroup.targets(entityType, e.getKey().entityType()))
            .map(Map.Entry::getValue)
            .distinct()
            .toList();
        if (entities.size() == 1)
          return entities.getFirst();
      }
      return entityType(entityType != null ? entityType.name() : "?");
    }

    /// Records a message from one lifeline to another, and gives the first
    String message(String from, String to) {
      ordered.add(from);
      ordered.add(to);
      return from;
    }

    String name(String alias) {
      return names.get(alias);
    }

    /// The lifelines in the order of their first messages between lifelines, and then those with none
    List<String> ordered() {
      return Stream.concat(ordered.stream(), names.keySet().stream()).distinct().toList();
    }
  }

}
