package com.github.thxmasj.backend.docdiagrams;

import static java.util.stream.Collectors.joining;

import java.io.IOException;
import java.lang.module.ModuleDescriptor;
import java.lang.module.ModuleDescriptor.Exports;
import java.lang.module.ModuleDescriptor.Provides;
import java.lang.module.ModuleDescriptor.Requires;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

/// The graph of the modules of the library, drawn from their `module-info.class` on the class path of doc-diagrams, so
/// it follows the descriptors as they change. The modules of the library are the modules of the parent pom with a
/// `module-info.java`, except the apps in `apps`, and drawing the graph fails if one of them isn't on the class path. Each module is a box with the packages it
/// exports, and the services it uses or provides. A solid arrow is a `requires` between modules of the library, bold if
/// it is `requires transitive`. A dashed arrow goes from a package to each module it is exported to, or to "everyone"
/// if it is exported to all modules. The modules the library requires from elsewhere, such as Reactor, are left out, as
/// are the apps, which aren't part of the library.
final class ModuleGraph {

  private static final String LIBRARY = "com.github.thxmasj.backend.";

  private final List<ModuleDescriptor> modules;

  private ModuleGraph(List<ModuleDescriptor> modules) {
    this.modules = modules;
  }

  /// The modules of the library on the class path, checked against the modules of the parent pom in the repository
  static ModuleGraph of(Path repository) throws IOException {
    var modules = new TreeMap<String, ModuleDescriptor>();
    for (var url : Collections.list(ModuleGraph.class.getClassLoader().getResources("module-info.class")))
      try (var input = url.openStream()) {
        var module = ModuleDescriptor.read(input);
        modules.putIfAbsent(module.name(), module);
      }
    var library = declared(repository);
    modules.keySet().retainAll(library);
    var missing = new TreeSet<>(library);
    missing.removeAll(modules.keySet());
    if (!missing.isEmpty())
      throw new IOException("Modules of the library missing from the class path of doc-diagrams: " + missing
          + ". Add them as dependencies of doc-diagrams.");
    return new ModuleGraph(List.copyOf(modules.values()));
  }

  /// The names of the modules of the library declared by the modules of the parent pom, which are all but the apps
  private static List<String> declared(Path repository) throws IOException {
    var names = new ArrayList<String>();
    // Without comments, so that a module commented out isn't counted
    var pom = Files.readString(repository.resolve("pom.xml")).replaceAll("(?s)<!--.*?-->", "");
    for (var module : MODULE.matcher(pom).results().map(result -> result.group(1)).toList()) {
      var descriptor = repository.resolve(module).resolve("src/main/java/module-info.java");
      if (module.startsWith("apps/") || !Files.exists(descriptor))
        continue;
      // Without comments, so that only the declaration itself is matched
      var source = Files.readString(descriptor).replaceAll("(?s)/\\*.*?\\*/|//[^\\n]*", "");
      var name = MODULE_NAME.matcher(source).results().findFirst()
          .orElseThrow(() -> new IOException("No module declared in " + descriptor))
          .group(1);
      names.add(name);
    }
    if (names.isEmpty())
      throw new IOException("No modules of the library in " + repository.toAbsolutePath().resolve("pom.xml"));
    return names;
  }

  private static final Pattern MODULE = Pattern.compile("<module>([^<]+)</module>");
  private static final Pattern MODULE_NAME = Pattern.compile("\\bmodule\\s+([\\w.]+)\\s*\\{");

  /// The graph in the DOT language of Graphviz, in the colours of the other diagrams
  String dot() {
    var dot = new StringBuilder("""
        digraph modules {
          graph [rankdir=LR, newrank=true, nodesep=0.15, ranksep=0.5,  fontname="Helvetica", bgcolor="transparent"]
          node [shape=plain, fontname="Helvetica", fontsize=11]
          edge [color="#4b5320", arrowsize=0.7]
          everyone [shape=ellipse, style="dashed,filled", fillcolor="#9bb08a", color="#4b5320", fontsize=11, label="everyone"]
          { rank=min; everyone }
        """);
    for (var module : modules)
      dot.append("  ").append(id(module.name())).append(" [label=<").append(label(module)).append(">]\n");
    for (var module : modules)
      for (var requires : module.requires().stream().sorted().toList())
        if (isDrawn(requires.name()))
          dot.append("  ").append(id(module.name())).append(" -> ").append(id(requires.name()))
              .append(requires.modifiers().contains(Requires.Modifier.TRANSITIVE) ? " [" + TRANSITIVE + "]" : "")
              .append('\n');
    for (var module : modules)
      for (Exports exports : drawnExports(module)) {
        // Declared from the module the package is exported to, the way the requires go, so that it is laid out with
        // them, and drawn with the arrowhead at its start
        var to = id(module.name()) + ":" + port(exports.source()) + ":w";
        if (exports.isQualified())
          for (var target : exports.targets().stream().filter(this::isDrawn).sorted().toList())
            dot.append("  ").append(id(target)).append(" -> ").append(to)
                .append(" [style=dashed, dir=back, arrowtail=empty]\n");
        else
          dot.append("  everyone -> ").append(to).append(" [style=dashed, dir=back, arrowtail=empty]\n");
      }
    dot.append(LEGEND);
    // The legend is put in the columns of http and core, where the graph has room for it, rather than above it
    if (isDrawn(LIBRARY + "http") && isDrawn(LIBRARY + "core"))
      dot.append("  { rank=same; legend_a; legend_b; legend_c; ").append(id(LIBRARY + "http")).append(" }\n")
          .append("  { rank=same; legend_requires; legend_transitive; legend_exports; ").append(id(LIBRARY + "core"))
          .append(" }\n");
    return dot.append("}\n").toString();
  }

  /// A `requires transitive` is drawn with a double arrowhead, as the module is passed on
  private static final String TRANSITIVE = "arrowhead=normalnormal";

  /// What the arrows mean, drawn with arrows like those of the graph, in a box like the info boxes of the documentation:
  /// a title bar in the colour of the modules, under which the box is transparent
  private static final String LEGEND = """
        subgraph cluster_legend {
          class=legend; labeljust=l; margin=8; color="#4b5320"
          label=<<table border="0" cellpadding="4" bgcolor="#9bb08a" width="440"><tr><td align="left"><font point-size="11"><b>Legend</b></font></td></tr></table>>
          node [shape=point, width=0.01, height=0.01, color=transparent]
          node [fontsize=10, class=legend]
          legend_requires [shape=plaintext, width=4.1, height=0.3, fixedsize=true, label="requires the module, using the packages it exports\\l"]
          legend_transitive [shape=plaintext, width=4.1, height=0.45, fixedsize=true, label="requires transitive: requires, and passes the module on,\\lso that a module requiring this one may use it too\\l"]
          legend_exports [shape=plaintext, width=4.1, height=0.3, fixedsize=true, label="exports the package to the module, or to everyone\\l"]
          legend_a -> legend_requires
          legend_b -> legend_transitive [%s]
          legend_c -> legend_exports [style=dashed, arrowhead=empty]
        }
      """.formatted(TRANSITIVE);

  private boolean isDrawn(String name) {
    return modules.stream().anyMatch(module -> module.name().equals(name));
  }

  /// The exports of the module drawn in its box, which are those to everyone or to a module in the graph. A package
  /// exported only to modules that aren't drawn, such as the apps, is left out, as it would have no arrow.
  private List<Exports> drawnExports(ModuleDescriptor module) {
    return module.exports().stream()
        .filter(exports -> !exports.isQualified() || exports.targets().stream().anyMatch(this::isDrawn))
        .sorted()
        .toList();
  }

  private String label(ModuleDescriptor module) {
    var rows = new ArrayList<String>();
    rows.add("<tr><td align=\"left\"><b>" + shortName(module.name()) + "</b></td></tr>");
    for (Exports exports : drawnExports(module))
      rows.add("<tr><td align=\"left\" port=\"" + port(exports.source()) + "\"><font point-size=\"10\">"
          + shortName(exports.source()) + "</font></td></tr>");
    if (!module.uses().isEmpty())
      rows.add(row("<i>uses " + module.uses().stream().sorted().map(ModuleGraph::simpleName).collect(joining(", ")) + "</i>"));
    if (!module.provides().isEmpty())
      rows.add(row("<i>provides " + module.provides().stream().map(Provides::service).sorted()
          .map(ModuleGraph::simpleName).collect(joining(", ")) + "</i>"));
    return "<table border=\"1\" cellborder=\"0\" cellspacing=\"0\" cellpadding=\"3\" bgcolor=\"#9bb08a\" color=\"#4b5320\">"
        + String.join("", rows) + "</table>";
  }

  private static String row(String text) {
    return "<tr><td align=\"left\"><font point-size=\"10\">" + text + "</font></td></tr>";
  }

  /// The name of a module or package without the prefix the library's modules and packages have in common, e.g.
  /// `core.database`
  private static String shortName(String name) {
    return name.startsWith(LIBRARY) ? name.substring(LIBRARY.length()) : name;
  }

  /// The quoted name of a module as a node of the graph
  private static String id(String module) {
    return "\"" + module + "\"";
  }

  /// The port of a package in the box of its module
  private static String port(String pkg) {
    return pkg.replace('.', '_');
  }

  private static String simpleName(String className) {
    return className.substring(className.lastIndexOf('.') + 1);
  }

}
