package com.github.thxmasj.backend.diagram;

/// The line under a diagram telling what it was generated from, e.g. `generated from com.example.Payments@1a2b3c4`:
/// the class or file the model is in, and the revision of the code. It is grey and small, which can be read in the light
/// and the dark colour scheme alike.
record Signature(String source, String revision) {

  private static final String COLOUR = "#888888";
  private static final int FONT_SIZE = 10;

  String text() {
    return "generated from " + source + "@" + revision;
  }

  /// The lines of a PlantUML source drawing the signature as a footer, on the right
  String plantUml() {
    return """
        skinparam footerFontColor %s
        skinparam footerFontSize %d
        right footer %s
        """.formatted(COLOUR, FONT_SIZE, text());
  }

  /// A Graphviz graph of the signature alone, to be drawn under a diagram
  String dot() {
    return """
        digraph { margin=0 bgcolor=transparent node [shape=plaintext fontname="Helvetica" fontsize=%d fontcolor="%s" margin="0.05,0.02"] \
        signature [label="%s"] }
        """.formatted(FONT_SIZE, COLOUR, text().replace("\\", "\\\\").replace("\"", "\\\""));
  }

  /// The source of a PlantUML diagram with the lines of the signature before its end, or as it is if there is none
  static String addTo(String plantUml, Signature signature) {
    if (signature == null)
      return plantUml;
    int end = plantUml.lastIndexOf("@enduml");
    return plantUml.substring(0, end) + signature.plantUml() + plantUml.substring(end);
  }
}
