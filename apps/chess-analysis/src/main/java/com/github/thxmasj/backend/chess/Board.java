package com.github.thxmasj.backend.chess;

import java.util.List;
import java.util.regex.Pattern;

/// A position as the engine gives it, its FEN, with its legal moves in UCI notation, e.g. `e2e4`, `e1g1` or `e7e8q`,
/// which the engine also gives. It translates between those and the standard algebraic notation (SAN) of PGN, so the
/// application needs no move generator of its own: the engine decides what is legal.
///
/// @param check whether the side to move is in check
record Board(String fen, List<String> legalMoves, boolean check) {

  private static final Pattern sanPattern = Pattern.compile("([NBRQK])?([a-h])?([1-8])?(x)?([a-h][1-8])(?:=?([NBRQ]))?");

  boolean whiteToMove() {
    return fen.split(" ")[1].equals("w");
  }

  int fullMove() {
    String[] fields = fen.split(" ");
    return fields.length > 5 ? Integer.parseInt(fields[5]) : 1;
  }

  boolean isMate() {
    return check && legalMoves.isEmpty();
  }

  /// The piece on a square, e.g. `P` for a white pawn or `n` for a black knight, or `.` if it is empty
  char at(String square) {
    int file = square.charAt(0) - 'a';
    int rank = square.charAt(1) - '1';
    String[] ranks = fen.split(" ")[0].split("/");
    String row = ranks[7 - rank];
    int f = 0;
    for (char c : row.toCharArray()) {
      if (Character.isDigit(c)) {
        f += c - '0';
        if (f > file)
          return '.';
      } else {
        if (f == file)
          return c;
        f++;
      }
    }
    return '.';
  }

  /// The legal move the SAN of PGN is, in UCI notation
  ///
  /// @throws IllegalArgumentException if it is not one legal move
  String uci(String san) {
    if (san.equals("O-O") || san.equals("O-O-O")) {
      char targetFile = san.equals("O-O") ? 'g' : 'c';
      return one(san, legalMoves.stream()
          .filter(m -> Character.toUpperCase(at(m.substring(0, 2))) == 'K')
          .filter(m -> Math.abs(m.charAt(0) - m.charAt(2)) == 2 && m.charAt(2) == targetFile)
          .toList());
    }
    var matcher = sanPattern.matcher(san);
    if (!matcher.matches())
      throw new IllegalArgumentException("Not a move: " + san);
    char piece = matcher.group(1) != null ? matcher.group(1).charAt(0) : 'P';
    String fromFile = matcher.group(2);
    String fromRank = matcher.group(3);
    String to = matcher.group(5);
    String promotion = matcher.group(6) != null ? matcher.group(6).toLowerCase() : null;
    return one(san, legalMoves.stream()
        .filter(m -> m.substring(2, 4).equals(to))
        .filter(m -> Character.toUpperCase(at(m.substring(0, 2))) == piece)
        .filter(m -> fromFile == null || m.charAt(0) == fromFile.charAt(0))
        .filter(m -> fromRank == null || m.charAt(1) == fromRank.charAt(0))
        .filter(m -> promotion == null ? m.length() == 4 : m.length() == 5 && m.substring(4).equals(promotion))
        .toList());
  }

  private String one(String san, List<String> candidates) {
    if (candidates.size() != 1)
      throw new IllegalArgumentException(
          (candidates.isEmpty() ? "Illegal move " : "Ambiguous move ") + san + " in the position " + fen
      );
    return candidates.getFirst();
  }

  /// The SAN of a legal move in UCI notation, without the suffix of check or mate, which depends on the position
  /// after it
  String san(String uci) {
    String from = uci.substring(0, 2);
    String to = uci.substring(2, 4);
    char piece = Character.toUpperCase(at(from));
    if (piece == 'K' && Math.abs(from.charAt(0) - to.charAt(0)) == 2)
      return to.charAt(0) == 'g' ? "O-O" : "O-O-O";
    boolean capture = at(to) != '.' || (piece == 'P' && from.charAt(0) != to.charAt(0));
    if (piece == 'P')
      return (capture ? from.charAt(0) + "x" : "") + to + (uci.length() == 5 ? "=" + Character.toUpperCase(uci.charAt(4)) : "");
    List<String> others = legalMoves.stream()
        .filter(m -> !m.substring(0, 2).equals(from) && m.substring(2, 4).equals(to))
        .filter(m -> Character.toUpperCase(at(m.substring(0, 2))) == piece)
        .toList();
    String disambiguation = "";
    if (!others.isEmpty()) {
      if (others.stream().noneMatch(m -> m.charAt(0) == from.charAt(0)))
        disambiguation = from.substring(0, 1);
      else if (others.stream().noneMatch(m -> m.charAt(1) == from.charAt(1)))
        disambiguation = from.substring(1, 2);
      else
        disambiguation = from;
    }
    return piece + disambiguation + (capture ? "x" : "") + to;
  }

}
