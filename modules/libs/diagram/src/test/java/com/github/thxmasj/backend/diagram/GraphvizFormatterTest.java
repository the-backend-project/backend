package com.github.thxmasj.backend.diagram;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GraphvizFormatterTest {

  private static final String WIDE = "digraph { rankdir=LR a -> b -> c -> d -> e -> f -> g -> h -> i -> j }";

  @Test
  void signatureIsDrawnUnderTheDiagramOnTheRight(@TempDir Path directory) throws IOException {
    var file = new GraphvizFormatter(WIDE).generatedFrom("com/example/wide.dot", "1a2b3c4")
        .formatToImage(new File(directory.toFile(), "wide.svg"));
    String svg = Files.readString(file.toPath());
    assertThat(svg).containsPattern("<text [^>]*fill=\"#888888\"[^>]*>generated from com/example/wide.dot@1a2b3c4</text>");
    var outer = Pattern.compile("<svg width=\"([0-9.]+)pt\"").matcher(svg);
    assertThat(outer.find()).isTrue();
    double width = Double.parseDouble(outer.group(1));
    var nested = Pattern.compile("<svg x=\"([0-9.]+)\" y=\"([0-9.]+)\" width=\"([0-9.]+)\"").matcher(svg);
    assertThat(nested.find()).isTrue();
    assertThat(Double.parseDouble(nested.group(1))).as("the diagram is on the left").isZero();
    assertThat(nested.find()).isTrue();
    double x = Double.parseDouble(nested.group(1)), y = Double.parseDouble(nested.group(2));
    assertThat(x).as("the signature is on the right").isPositive();
    assertThat(x + Double.parseDouble(nested.group(3))).isEqualTo(width);
    assertThat(y).as("the signature is under the diagram").isPositive();
  }

  @Test
  void unsignedDiagramIsDotsOwnSvg(@TempDir Path directory) throws IOException {
    var file = new GraphvizFormatter(WIDE).formatToImage(new File(directory.toFile(), "wide.svg"));
    assertThat(Files.readString(file.toPath())).doesNotContain("generated from", "<svg x=");
  }
}
