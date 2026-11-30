package com.github.thxmasj.backend.chess;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/// Reads and writes games in the Portable Game Notation (PGN). Reading checks the syntax only: whether the moves are
/// legal is told by the engine, which knows the rules.
final class Pgn {

  /// The longest PGN accepted, which is stored in the event log
  static final int maxLength = 64 * 1024;
  /// The most half-moves accepted, as the engine searches every position
  static final int maxPlies = 600;

  private static final Pattern tagPattern = Pattern.compile("\\[\\s*([A-Za-z0-9_]+)\\s+\"((?:[^\"\\\\]|\\\\.)*)\"\\s*]");
  private static final Pattern sanPattern = Pattern.compile(
      "(O-O(-O)?|0-0(-0)?|[NBRQK]?[a-h]?[1-8]?x?[a-h][1-8](=?[NBRQ])?)[+#]?[!?]*"
  );
  private static final Pattern moveNumberPattern = Pattern.compile("[0-9]+\\.*");
  private static final List<String> results = List.of("1-0", "0-1", "1/2-1/2", "*");

  private Pgn() {}

  /// A game: its tags in the order given, its moves in standard algebraic notation without annotations, and its
  /// result
  record Game(Map<String, String> tags, List<String> moves, String result) {

    /// The position the game starts from, or null for the standard starting position
    String startFen() {
      return "1".equals(tags.get("SetUp")) || tags.containsKey("FEN") ? tags.get("FEN") : null;
    }
  }

  /// Reads one game. Comments, variations and annotations are skipped.
  ///
  /// @throws IllegalArgumentException if the text is not one game in PGN
  static Game read(String text) {
    if (text == null || text.isBlank())
      throw new IllegalArgumentException("No game");
    if (text.length() > maxLength)
      throw new IllegalArgumentException("A game is at most " + maxLength + " characters");
    var tags = new LinkedHashMap<String, String>();
    var moves = new ArrayList<String>();
    String result = null;
    int i = text.startsWith("﻿") ? 1 : 0;
    int n = text.length();
    while (i < n) {
      char c = text.charAt(i);
      if (Character.isWhitespace(c)) {
        i++;
      } else if (result != null) {
        throw new IllegalArgumentException("More than one game, or text after the result");
      } else if (c == '[') {
        if (!moves.isEmpty())
          throw new IllegalArgumentException("A tag after the moves");
        int end = text.indexOf('\n', i);
        String line = text.substring(i, end < 0 ? n : end).strip();
        var matcher = tagPattern.matcher(line);
        if (!matcher.matches())
          throw new IllegalArgumentException("Invalid tag: " + abbreviate(line));
        tags.put(matcher.group(1), matcher.group(2).replace("\\\"", "\"").replace("\\\\", "\\"));
        i = end < 0 ? n : end;
      } else if (c == '{') {
        int end = text.indexOf('}', i);
        if (end < 0)
          throw new IllegalArgumentException("A comment which is not closed");
        i = end + 1;
      } else if (c == ';' || c == '%') {
        int end = text.indexOf('\n', i);
        i = end < 0 ? n : end;
      } else if (c == '(') {
        i = skipVariation(text, i);
      } else if (c == ')') {
        throw new IllegalArgumentException("A variation which is not opened");
      } else {
        int end = i;
        while (end < n && !Character.isWhitespace(text.charAt(end)) && "{(;)".indexOf(text.charAt(end)) < 0)
          end++;
        String token = text.substring(i, end);
        i = end;
        // A move number may be written together with the move, as in 1.e4
        var number = moveNumberPattern.matcher(token);
        if (number.lookingAt() && number.end() < token.length() && token.charAt(number.end() - 1) == '.')
          token = token.substring(number.end());
        if (moveNumberPattern.matcher(token).matches() || token.startsWith("$") || token.matches("[!?]+")) {
          continue;
        }
        if (results.contains(token)) {
          result = token;
        } else if (sanPattern.matcher(token).matches()) {
          moves.add(token.replaceAll("[+#!?]+$", "").replace('0', 'O'));
          if (moves.size() > maxPlies)
            throw new IllegalArgumentException("A game has at most " + maxPlies + " half-moves");
        } else {
          throw new IllegalArgumentException("Not a move: " + abbreviate(token));
        }
      }
    }
    if (moves.isEmpty())
      throw new IllegalArgumentException("A game without moves");
    return new Game(tags, moves, result != null ? result : tags.getOrDefault("Result", "*"));
  }

  private static int skipVariation(String text, int start) {
    int depth = 0;
    for (int i = start; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c == '{') {
        int end = text.indexOf('}', i);
        if (end < 0)
          break;
        i = end;
      } else if (c == '(') {
        depth++;
      } else if (c == ')' && --depth == 0) {
        return i + 1;
      }
    }
    throw new IllegalArgumentException("A variation which is not closed");
  }

  private static String abbreviate(String s) {
    return s.length() > 40 ? s.substring(0, 40) + "..." : s;
  }

  /// A move as written: its text in standard algebraic notation with the annotation symbol, e.g. `Qh5??`, the
  /// comment after it, if any, and a variation of one move in its place, if any
  record WrittenMove(String san, String comment, String variation) {}

  /// Writes a game with its moves annotated, in lines of about 80 characters
  ///
  /// @param fullMove the number of the first move, and whether white moves first
  static String write(Map<String, String> tags, List<WrittenMove> moves, String result, int fullMove, boolean whiteFirst) {
    var out = new StringBuilder();
    tags.forEach((name, value) -> out.append('[').append(name).append(" \"")
        .append(value.replace("\\", "\\\\").replace("\"", "\\\"")).append("\"]\n"));
    out.append('\n');
    var line = new StringBuilder();
    var tokens = new ArrayList<String>();
    boolean white = whiteFirst;
    int number = fullMove;
    boolean needNumber = true;
    for (WrittenMove move : moves) {
      if (white)
        tokens.add(number + ". " + move.san());
      else
        tokens.add(needNumber ? number + "... " + move.san() : move.san());
      needNumber = false;
      if (move.comment() != null) {
        tokens.add("{ " + move.comment().replace("}", ")") + " }");
        needNumber = true;
      }
      if (move.variation() != null) {
        tokens.add("( " + (white ? number + ". " : number + "... ") + move.variation() + " )");
        needNumber = true;
      }
      if (!white)
        number++;
      white = !white;
    }
    tokens.add(result);
    for (String token : tokens) {
      // A move with its number, a comment or a variation is kept on one line, unless it is longer than a line, which
      // is split between words, but never before the end of the comment or the variation
      if (!line.isEmpty() && line.length() + 1 + token.length() > 80) {
        out.append(line).append('\n');
        line.setLength(0);
      }
      for (String word : token.split(" ")) {
        boolean closing = word.equals("}") || word.equals(")");
        if (!line.isEmpty() && !closing && line.length() + 1 + word.length() > 80) {
          out.append(line).append('\n');
          line.setLength(0);
        }
        if (!line.isEmpty())
          line.append(' ');
        line.append(word);
      }
    }
    out.append(line).append('\n');
    return out.toString();
  }

}
