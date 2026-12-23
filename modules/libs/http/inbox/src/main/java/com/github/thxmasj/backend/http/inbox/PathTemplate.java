package com.github.thxmasj.backend.http.inbox;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.net.URI;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// The path of the requests of an inbox request, e.g. `/orders/{orderId}`: segments which are either literal or a
/// parameter, `{name}`, which matches one non-empty segment. The query string of a request is not part of its path.
final class PathTemplate {

  private static final Pattern PARAMETER = Pattern.compile("\\{([A-Za-z_][A-Za-z0-9_]*)}");

  private final String template;
  // A literal segment, or null where the segment is a parameter
  private final List<String> literals;
  // The name of the parameter of a segment, or null where the segment is literal
  private final List<String> parameterNames;
  private final List<String> parameters;

  private PathTemplate(String template, List<String> literals, List<String> parameterNames) {
    this.template = template;
    this.literals = literals;
    this.parameterNames = parameterNames;
    this.parameters = parameterNames.stream().filter(Objects::nonNull).toList();
  }

  /// @throws IllegalArgumentException if the template doesn't start with `/`, a segment has a brace which doesn't
  ///                                  make it a whole parameter, or two parameters have the same name
  static PathTemplate parse(String template) {
    Objects.requireNonNull(template);
    if (!template.startsWith("/"))
      throw new IllegalArgumentException("The path template " + template + " doesn't start with /");
    List<String> literals = new ArrayList<>();
    List<String> parameterNames = new ArrayList<>();
    var names = new HashSet<String>();
    for (String segment : template.split("/", -1)) {
      Matcher matcher = PARAMETER.matcher(segment);
      if (matcher.matches()) {
        if (!names.add(matcher.group(1)))
          throw new IllegalArgumentException("The path template " + template + " has the parameter " + matcher.group(1) + " twice");
        literals.add(null);
        parameterNames.add(matcher.group(1));
      } else if (segment.contains("{") || segment.contains("}") || segment.contains("?") || segment.contains("#")) {
        throw new IllegalArgumentException("The path template " + template + " has a segment which is neither literal nor a parameter: " + segment);
      } else {
        literals.add(segment);
        parameterNames.add(null);
      }
    }
    return new PathTemplate(template, Collections.unmodifiableList(literals), Collections.unmodifiableList(parameterNames));
  }

  /// The names of the parameters, in the order they are in the path
  List<String> parameters() {
    return parameters;
  }

  boolean hasParameter(String name) {
    return parameters.contains(name);
  }

  /// The values of the parameters in the path of the URI, decoded, or null if the path doesn't match
  Map<String, String> match(URI uri) {
    String path = uri.getRawPath();
    if (path == null)
      return null;
    String[] segments = path.split("/", -1);
    if (segments.length != literals.size())
      return null;
    var values = new LinkedHashMap<String, String>();
    for (int i = 0; i < segments.length; i++) {
      String segment;
      try {
        // A plus is a plus in a path, not a space as in a form
        segment = URLDecoder.decode(segments[i].replace("+", "%2B"), UTF_8);
      } catch (IllegalArgumentException _) {
        return null;
      }
      if (parameterNames.get(i) != null) {
        if (segment.isEmpty())
          return null;
        values.put(parameterNames.get(i), segment);
      } else if (!segment.equals(literals.get(i))) {
        return null;
      }
    }
    return values;
  }

  @Override
  public String toString() {
    return template;
  }

}
