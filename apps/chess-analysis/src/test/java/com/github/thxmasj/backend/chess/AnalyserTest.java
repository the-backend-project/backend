package com.github.thxmasj.backend.chess;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.github.thxmasj.backend.chess.Analysis.Classification;
import com.github.thxmasj.backend.chess.Analysis.Move;
import java.io.IOException;
import java.time.Duration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/// Analyses games with Stockfish, which is skipped where it is not installed, as `stockfish` on the path or at
/// `STOCKFISH_PATH`
public class AnalyserTest {

  private static final String path = System.getenv().getOrDefault("STOCKFISH_PATH", "stockfish");
  private static EngineService service;

  @BeforeAll
  public static void setUp() {
    assumeTrue(installed(), "Stockfish is not installed");
    service = new EngineService(new EngineService.Settings(new Analyser.Settings(path, 10, 1, 16), 1, Duration.ofMinutes(1)));
  }

  private static boolean installed() {
    try {
      Process process = new ProcessBuilder(path).start();
      process.getOutputStream().close();
      return process.waitFor() == 0;
    } catch (IOException | InterruptedException e) {
      return false;
    }
  }

  @Test
  public void findsTheBlunderOfTheScholarsMate() {
    Analysis analysis = service.analyse(Pgn.read("""
        [White "Scholar"]
        [Black "Victim"]

        1. e4 e5 2. Bc4 Nc6 3. Qh5 Nf6 4. Qxf7 1-0
        """));
    assertThat(analysis.error()).isNull();
    assertThat(analysis.engine()).startsWith("Stockfish");
    assertThat(analysis.moves()).extracting(Move::san).containsExactly("e4", "e5", "Bc4", "Nc6", "Qh5", "Nf6", "Qxf7#");
    Move blunder = analysis.moves().get(5);
    assertThat(blunder.classification()).isEqualTo(Classification.Blunder);
    assertThat(blunder.white()).isFalse();
    assertThat(blunder.moveNumber()).isEqualTo(3);
    assertThat(blunder.best()).isIn("g6", "Qe7", "Qf6");
    assertThat(analysis.moves().get(6).evaluation()).isEqualTo("#0");
    assertThat(analysis.black().blunders()).isEqualTo(1);
    assertThat(analysis.white().blunders()).isZero();
    assertThat(analysis.annotatedPgn().replaceAll("\\s+", " "))
        .contains("[Annotator \"Stockfish")
        .contains("3... Nf6?? { [%eval #1] Blunder. " + blunder.best() + " was best. } ( 3... " + blunder.best() + " )")
        .contains("4. Qxf7#")
        .endsWith("1-0 ");
  }

  @Test
  public void startsFromTheFenOfTheGame() {
    Analysis analysis = service.analyse(Pgn.read("""
        [SetUp "1"]
        [FEN "6k1/5ppp/8/8/8/8/5PPP/R5K1 w - - 0 1"]

        1. Ra8# 1-0
        """));
    assertThat(analysis.moves()).extracting(Move::san).containsExactly("Ra8#");
    assertThat(analysis.moves().getFirst().classification()).isEqualTo(Classification.Best);
  }

  @Test
  public void refusesAnIllegalMove() {
    Analysis analysis = service.analyse(Pgn.read("1. e4 e5 2. Ke3 *"));
    assertThat(analysis.error()).startsWith("Illegal move Ke3");
  }

}
