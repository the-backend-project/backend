package com.github.thxmasj.backend.chess;

import java.util.List;
import java.util.Map;

/// The analysis of a game by the engine, as the engine service answers it, or why it could not be analysed
///
/// @param engine       the name and version of the engine, e.g. `Stockfish 19`
/// @param depth        the depth every position was searched to
/// @param tags         the tags of the game
/// @param result       the result of the game, e.g. `1-0`
/// @param moves        every move of the game
/// @param white        the play of white
/// @param black        the play of black
/// @param annotatedPgn the game with the engine's evaluation after every move, and the best move in place of every
///                     inaccuracy, mistake and blunder
/// @param error        why the game could not be analysed, e.g. an illegal move, or null if it was
public record Analysis(
    String engine,
    Integer depth,
    Map<String, String> tags,
    String result,
    List<Move> moves,
    Side white,
    Side black,
    String annotatedPgn,
    String error
) {

  static Analysis refused(String error) {
    return new Analysis(null, null, null, null, null, null, null, null, error);
  }

  /// How good a move is, by how much it lowers the chance of winning of the side making it, as Lichess classifies
  /// moves
  public enum Classification {
    Best, Good, Inaccuracy, Mistake, Blunder;

    static Classification of(boolean best, double winChanceLoss) {
      if (winChanceLoss >= 15)
        return Blunder;
      if (winChanceLoss >= 10)
        return Mistake;
      if (winChanceLoss >= 5)
        return Inaccuracy;
      return best ? Best : Good;
    }
  }

  /// A move of the game
  ///
  /// @param ply            the number of the half-move, from 1
  /// @param moveNumber     the number of the move, as in the PGN
  /// @param white          whether white made it
  /// @param san            the move in standard algebraic notation, e.g. `Nf3`
  /// @param best           the move the engine found best, in standard algebraic notation, or the move itself
  /// @param evaluation     the evaluation after the move, from white's side, as in PGN, e.g. `0.35` or `#-3`
  /// @param centipawnLoss  how much worse the move is than the best one, in centipawns, from 0 to 2000
  /// @param winChanceLoss  how much the move lowers the chance of winning of the side making it, in percentage points
  /// @param classification how good the move is
  public record Move(
      int ply,
      int moveNumber,
      boolean white,
      String san,
      String best,
      String evaluation,
      int centipawnLoss,
      double winChanceLoss,
      Classification classification
  ) {}

  /// The play of one side
  ///
  /// @param accuracy              the mean of the accuracy of the moves, from 0 to 100, as Lichess calculates the
  ///                              accuracy of a move
  /// @param averageCentipawnLoss  the mean centipawn loss of the moves
  public record Side(double accuracy, int averageCentipawnLoss, int inaccuracies, int mistakes, int blunders) {}

}
