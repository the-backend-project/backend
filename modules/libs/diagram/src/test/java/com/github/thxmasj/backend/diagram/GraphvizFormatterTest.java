package com.github.thxmasj.backend.diagram;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

/// Tests the stacking of the SVGs written by `dot` on SVGs of the same shape, as `dot` isn't installed where the tests
/// are run. The documentation's build renders the diagrams with it.
class GraphvizFormatterTest {

  private static String svg(String id, int width, int height) {
    return """
        <?xml version="1.0" encoding="UTF-8" standalone="no"?>
        <svg width="%dpt" height="%dpt" viewBox="0.00 0.00 %d.00 %d.00" xmlns="http://www.w3.org/2000/svg">
        <g id="%s" class="graph"></g>
        </svg>
        """.formatted(width, height, width, height, id);
  }

  @Test
  void signatureIsStackedUnderTheDiagramOnTheRight() {
    String stacked = GraphvizFormatter.stack(List.of(svg("diagram", 400, 300), svg("signature", 150, 12)), true);
    assertThat(stacked)
        .contains("<svg width=\"400.0pt\" height=\"312.0pt\" viewBox=\"0 0 400.0 312.0\"")
        .contains("<svg x=\"0.0\" y=\"0.0\" width=\"400.0\" height=\"300.0\"")
        .contains("<svg x=\"250.0\" y=\"300.0\" width=\"150.0\" height=\"12.0\"")
        .contains("id=\"s0_diagram\"", "id=\"s1_signature\"");
  }

  @Test
  void diagramsWithoutSignatureAreLeftAligned() {
    String stacked = GraphvizFormatter.stack(List.of(svg("diagram", 400, 300), svg("legend", 150, 40)), false);
    assertThat(stacked).contains("<svg x=\"0.0\" y=\"300.0\" width=\"150.0\" height=\"40.0\"");
  }

  @Test
  void signatureIsAGreyGraphWithATransparentBackground() {
    assertThat(new Signature("com/example/wide.dot", "1a2b3c4").dot())
        .contains("bgcolor=transparent", "fontcolor=\"#888888\"", "label=\"generated from com/example/wide.dot@1a2b3c4\"");
  }
}
