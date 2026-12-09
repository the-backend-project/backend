package com.github.thxmasj.backend.diagram;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/// A diagram drawn by hand in the DOT language of Graphviz, for what isn't an entity type, such as how the event logs
/// of several entities relate. It is rendered with `dot`, which must be on the path, into an SVG which takes the colour
/// scheme of the page like the other diagrams: in dark mode, its edges and their labels are drawn in light colours. More
/// diagrams, such as a legend, can be drawn under it in the same image.
public final class GraphvizFormatter {

  private final List<String> sources;

  /// The diagram of the source, with the diagrams of the others, such as a legend, under it in the same image
  public GraphvizFormatter(String source, String... below) {
    this.sources = Stream.concat(Stream.of(source), Stream.of(below)).toList();
  }

  /// Renders the diagram into the SVG file, and returns it
  public File formatToImage(File file) throws IOException {
    var svgs = new ArrayList<String>();
    for (var source : sources)
      svgs.add(render(source));
    var svg = svgs.size() == 1 ? svgs.getFirst() : stack(svgs);
    Files.writeString(file.toPath(), DiagramColours.addGraphvizStyle(svg));
    return file;
  }

  private static final Pattern SIZE = Pattern.compile("<svg width=\"([0-9.]+)pt\" height=\"([0-9.]+)pt\"");

  /// The SVGs one under the other, left-aligned, each nested in an SVG of the size of all of them
  private static String stack(List<String> svgs) {
    var nested = new StringBuilder();
    double width = 0, height = 0;
    for (int i = 0; i < svgs.size(); i++) {
      // Each SVG written by dot numbers its ids from the start, so they are prefixed to stay unique in the stack
      var root = svgs.get(i).substring(svgs.get(i).indexOf("<svg")).replace(" id=\"", " id=\"s" + i + "_");
      var size = SIZE.matcher(root);
      if (!size.lookingAt())
        throw new IllegalStateException("No size in the SVG written by dot");
      double w = Double.parseDouble(size.group(1)), h = Double.parseDouble(size.group(2));
      // The nested SVG is sized in the points of the outer one, not in absolute units
      nested.append("<svg x=\"0\" y=\"").append(height).append("\" width=\"").append(w).append("\" height=\"").append(h)
          .append('"').append(root.substring(size.end())).append('\n');
      width = Math.max(width, w);
      height += h;
    }
    return "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"no\"?>\n"
        + "<svg width=\"" + width + "pt\" height=\"" + height + "pt\" viewBox=\"0 0 " + width + " " + height + "\" "
        + "xmlns=\"http://www.w3.org/2000/svg\" xmlns:xlink=\"http://www.w3.org/1999/xlink\">\n" + nested + "</svg>\n";
  }

  private static String render(String source) throws IOException {
    var dot = new ProcessBuilder("dot", "-Tsvg").redirectError(ProcessBuilder.Redirect.INHERIT).start();
    try (var input = dot.getOutputStream()) {
      input.write(source.getBytes(UTF_8));
    }
    String svg;
    try (var output = dot.getInputStream()) {
      svg = new String(output.readAllBytes(), UTF_8);
    }
    try {
      if (dot.waitFor() != 0)
        throw new IOException("dot failed with exit code " + dot.exitValue());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted while waiting for dot", e);
    }
    return svg;
  }

}
