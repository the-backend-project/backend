package com.github.thxmasj.backend.docdiagrams;

import static java.util.stream.Collectors.joining;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.module.ModuleDescriptor;
import java.lang.module.ModuleDescriptor.Exports;
import java.lang.module.ModuleDescriptor.Provides;
import java.lang.module.ModuleDescriptor.Requires;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.jar.JarFile;
import java.util.stream.Stream;

/// The graph of the modules of the library, drawn from their `module-info.class` in the jars that doc-diagrams depends
/// on, so it follows the descriptors as they change. A module of the library is in the graph only if doc-diagrams
/// depends on it, and drawing the graph fails if a module in it requires, or exports a package to, one that isn't. Each module is a box with the packages it exports, and the services it uses or
/// provides. A solid arrow is a `requires` between modules of the library, bold if it is `requires transitive`. A
/// dashed arrow goes from a package to each module it is exported to, or to "everyone" if it is exported to all
/// modules. The modules the library requires from elsewhere, such as Reactor, are left out, as are
/// the apps, which aren't part of the library.
final class ModuleGraph {

  private static final String LIBRARY = "com.github.thxmasj.backend.";
  private static final Set<String> APPS = Set.of(
      LIBRARY + "helloworld",
      LIBRARY + "helloworld.backoffice",
      LIBRARY + "identityprovider",
      LIBRARY + "identityprovider.backoffice"
  );

  private final List<ModuleDescriptor> modules;

  private ModuleGraph(List<ModuleDescriptor> modules) {
    this.modules = modules;
  }

  /// The modules of the library among the jars in the directory
  static ModuleGraph of(Path jars) throws IOException {
    try (Stream<Path> files = Files.list(jars)) {
      var modules = files
          .filter(file -> file.toString().endsWith(".jar"))
          .map(ModuleGraph::descriptor)
          .flatMap(Stream::ofNullable)
          .filter(module -> module.name().startsWith(LIBRARY) && !APPS.contains(module.name()))
          .sorted(Comparator.comparing(ModuleDescriptor::name))
          .toList();
      if (modules.isEmpty())
        throw new IOException("No modules of the library in " + jars.toAbsolutePath());
      var names = modules.stream().map(ModuleDescriptor::name).toList();
      var missing = modules.stream()
          .flatMap(module -> Stream.concat(
              module.requires().stream().map(Requires::name),
              module.exports().stream().flatMap(exports -> exports.targets().stream())))
          .filter(name -> name.startsWith(LIBRARY) && !APPS.contains(name) && !names.contains(name))
          .distinct()
          .sorted()
          .toList();
      if (!missing.isEmpty())
        throw new IOException("Modules of the library missing from " + jars.toAbsolutePath() + ": " + missing
            + ". Add them as dependencies of doc-diagrams.");
      return new ModuleGraph(modules);
    }
  }

  /// The descriptor of the module in the jar, or null if it isn't a module of its own, such as a library on the class
  /// path, which would get an automatic module
  private static ModuleDescriptor descriptor(Path jar) {
    try (var file = new JarFile(jar.toFile())) {
      var entry = file.getEntry("module-info.class");
      if (entry == null)
        return null;
      try (var input = file.getInputStream(entry)) {
        return ModuleDescriptor.read(input);
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /// The graph in the DOT language of Graphviz, in the colours of the other diagrams
  String dot() {
    var dot = new StringBuilder("""
        digraph modules {
          graph [rankdir=LR, nodesep=0.15, ranksep=0.5,  fontname="Helvetica", bgcolor="transparent"]
          node [shape=plain, fontname="Helvetica", fontsize=11]
          edge [color="#4b5320", arrowsize=0.7]
          everyone [shape=ellipse, style=dashed, color="#4b5320", fontsize=11, label="everyone"]
          { rank=min; everyone }
        """);
    dot.append("  legend [label=<").append(LEGEND).append(">]\n");
    for (var module : modules)
      dot.append("  ").append(id(module.name())).append(" [label=<").append(label(module)).append(">]\n");
    for (var module : modules)
      for (var requires : module.requires().stream().sorted().toList())
        if (isLibrary(requires.name()))
          dot.append("  ").append(id(module.name())).append(" -> ").append(id(requires.name()))
              .append(requires.modifiers().contains(Requires.Modifier.TRANSITIVE) ? " [penwidth=2.2]" : "")
              .append('\n');
    for (var module : modules)
      for (Exports exports : module.exports().stream().sorted().toList()) {
        // Declared from the module the package is exported to, the way the requires go, so that it is laid out with
        // them, and drawn with the arrowhead at its start
        var to = id(module.name()) + ":" + port(exports.source()) + ":w";
        if (exports.isQualified())
          for (var target : exports.targets().stream().filter(this::isLibrary).sorted().toList())
            dot.append("  ").append(id(target)).append(" -> ").append(to)
                .append(" [style=dashed, dir=back, arrowtail=empty]\n");
        else
          dot.append("  everyone -> ").append(to).append(" [style=dashed, dir=back, arrowtail=empty]\n");
      }
    return dot.append("}\n").toString();
  }

  /// What the boxes and arrows mean, drawn in the graph as a box of its own
  private static final String LEGEND = "<table border=\"1\" cellborder=\"0\" cellspacing=\"0\" cellpadding=\"3\" "
      + "color=\"#4b5320\" style=\"dashed\">"
      + "<tr><td align=\"left\"><b>Legend</b></td></tr>"
      + row("A box is a module, with the packages it exports,")
      + row("and the services it uses or provides")
      + row("━━▶ requires transitive")
      + row("──▶ requires")
      + row("- - ▷ exports the package to the module, or to everyone")
      + "</table>";

  private boolean isLibrary(String name) {
    return modules.stream().anyMatch(module -> module.name().equals(name));
  }

  private static String label(ModuleDescriptor module) {
    var rows = new ArrayList<String>();
    rows.add("<tr><td align=\"left\"><b>" + shortName(module.name()) + "</b></td></tr>");
    for (Exports exports : module.exports().stream().sorted().toList())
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
