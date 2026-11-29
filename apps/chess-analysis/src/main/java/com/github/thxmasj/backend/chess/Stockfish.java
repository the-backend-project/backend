package com.github.thxmasj.backend.chess;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.io.OutputStreamWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/// A Stockfish process, which the application talks to by the Universal Chess Interface (UCI) over its standard input
/// and output. Each analysis has a process of its own, which is stopped when the analysis is done, so analyses never
/// share the engine's hash table and a crashed engine affects one analysis only.
final class Stockfish implements AutoCloseable {

  private static final Pattern movePattern = Pattern.compile("([a-h][1-8][a-h][1-8][qrbn]?): [0-9]+");
  private static final Pattern scorePattern = Pattern.compile(" score (cp|mate) (-?[0-9]+)( lowerbound| upperbound)?");

  /// A score of a position from the side to move, in centipawns or as mate in a number of moves, negative if the side
  /// to move is mated
  record Score(Integer centipawns, Integer mate) {

    Score negate() {
      return new Score(centipawns != null ? -centipawns : null, mate != null ? -mate : null);
    }

    /// The chance of winning in percent, as Lichess calculates it from the centipawns
    double winChance() {
      if (mate != null)
        // Mate in 0 is the side to move mated
        return mate > 0 ? 100 : 0;
      double cp = Math.max(-1000, Math.min(1000, centipawns));
      return 50 + 50 * (2 / (1 + Math.exp(-0.00368208 * cp)) - 1);
    }

    /// The centipawns, with a mate taken as 1000
    int boundedCentipawns() {
      if (mate != null)
        return mate > 0 ? 1000 : -1000;
      return Math.max(-1000, Math.min(1000, centipawns));
    }

    /// The score as in a PGN comment, `[%eval 0.35]` or `[%eval #-3]`, in pawns
    String pgn() {
      return mate != null ? "#" + mate : String.format(Locale.ROOT, "%.2f", centipawns / 100.0);
    }
  }

  /// The best move of a position and its score, or no move if the game is over
  record Search(String bestMove, Score score) {}

  private final Process process;
  private final Writer input;
  private final BufferedReader output;
  private final String name;

  Stockfish(String path, int threads, int hashMegabytes) {
    try {
      process = new ProcessBuilder(path).redirectErrorStream(true).start();
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to start the engine " + path, e);
    }
    input = new OutputStreamWriter(process.getOutputStream(), UTF_8);
    output = new BufferedReader(new InputStreamReader(process.getInputStream(), UTF_8));
    send("uci");
    name = readUntil(line -> line.equals("uciok")).stream()
        .filter(line -> line.startsWith("id name "))
        .map(line -> line.substring("id name ".length()))
        .findFirst()
        .orElse("Unknown engine");
    send("setoption name Threads value " + threads);
    send("setoption name Hash value " + hashMegabytes);
    send("ucinewgame");
    ready();
  }

  /// The name and version of the engine, e.g. `Stockfish 19`
  String name() {
    return name;
  }

  /// The position after the moves from the starting position, or from the FEN if it isn't null
  Board board(String startFen, List<String> moves) {
    position(startFen, moves);
    send("d");
    String fen = null;
    boolean check = false;
    for (String line : readUntil(line -> line.startsWith("Checkers:"))) {
      if (line.startsWith("Fen: "))
        fen = line.substring("Fen: ".length()).strip();
      else if (line.startsWith("Checkers:"))
        check = !line.substring("Checkers:".length()).isBlank();
    }
    if (fen == null)
      throw new IllegalStateException("The engine gave no position");
    send("go perft 1");
    var legalMoves = new ArrayList<String>();
    for (String line : readUntil(line -> line.startsWith("Nodes searched"))) {
      var matcher = movePattern.matcher(line);
      if (matcher.matches())
        legalMoves.add(matcher.group(1));
    }
    return new Board(fen, List.copyOf(legalMoves), check);
  }

  /// Searches the position after the moves to the depth
  Search search(String startFen, List<String> moves, int depth) {
    position(startFen, moves);
    send("go depth " + depth);
    Score score = null;
    String bestMove = null;
    for (String line : readUntil(line -> line.startsWith("bestmove"))) {
      if (line.startsWith("info") && !line.contains(" multipv 2")) {
        var matcher = scorePattern.matcher(line);
        // A bound is a score of an aborted search, which a later line replaces
        if (matcher.find() && (matcher.group(3) == null || score == null)) {
          int value = Integer.parseInt(matcher.group(2));
          score = matcher.group(1).equals("cp") ? new Score(value, null) : new Score(null, value);
        }
      } else if (line.startsWith("bestmove")) {
        String move = line.split(" ")[1];
        bestMove = move.equals("(none)") ? null : move;
      }
    }
    if (score == null)
      throw new IllegalStateException("The engine gave no score");
    return new Search(bestMove, score);
  }

  private void position(String startFen, List<String> moves) {
    var command = new StringBuilder("position ").append(startFen == null ? "startpos" : "fen " + startFen);
    if (!moves.isEmpty())
      command.append(" moves ").append(String.join(" ", moves));
    send(command.toString());
  }

  private void ready() {
    send("isready");
    readUntil(line -> line.equals("readyok"));
  }

  private void send(String command) {
    try {
      input.write(command);
      input.write('\n');
      input.flush();
    } catch (IOException e) {
      throw new UncheckedIOException("The engine stopped", e);
    }
  }

  private List<String> readUntil(Predicate<String> last) {
    var lines = new ArrayList<String>();
    try {
      String line;
      while ((line = output.readLine()) != null) {
        lines.add(line);
        if (last.test(line.strip()))
          return lines;
      }
    } catch (IOException e) {
      throw new UncheckedIOException("The engine stopped", e);
    }
    throw new IllegalStateException("The engine stopped");
  }

  @Override
  public void close() {
    try {
      send("quit");
    } catch (UncheckedIOException _) {
      // It has stopped already
    }
    process.destroy();
  }

  /// Stops the process at once, e.g. when an analysis takes too long, which fails the analysis reading from it
  void kill() {
    process.destroyForcibly();
  }

}
