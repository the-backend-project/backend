package com.github.thxmasj.backend.chess;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.List;
import org.junit.jupiter.api.Test;

public class PgnTest {

  @Test
  public void readsTagsMovesAndResultSkippingCommentsVariationsAndAnnotations() {
    var game = Pgn.read("""
        [Event "Club \\"Open\\""]
        [White "A"]
        [Black "B"]
        [Result "1-0"]

        1. e4 {best by test} e5 2.Nf3 Nc6 (2... d6 3. d4 (3. Bc4)) 3. Bb5 a6?! $6 ; Morphy
        4. Ba4 Nf6 5. O-O Be7 6. Re1+ 0-0 7. e8=Q# 1-0
        """);
    assertThat(game.tags()).containsEntry("Event", "Club \"Open\"").containsEntry("White", "A");
    assertThat(game.moves()).containsExactly("e4", "e5", "Nf3", "Nc6", "Bb5", "a6", "Ba4", "Nf6", "O-O", "Be7", "Re1", "O-O", "e8=Q");
    assertThat(game.result()).isEqualTo("1-0");
    assertThat(game.startFen()).isNull();
  }

  @Test
  public void refusesWhatIsNotOneGame() {
    assertThatThrownBy(() -> Pgn.read("")).hasMessage("No game");
    assertThatThrownBy(() -> Pgn.read("[Event \"x\"]\n*")).hasMessage("A game without moves");
    assertThatThrownBy(() -> Pgn.read("1. e4 e5 1-0\n\n1. d4 *")).hasMessage("More than one game, or text after the result");
    assertThatThrownBy(() -> Pgn.read("1. e4 hello")).hasMessage("Not a move: hello");
    assertThatThrownBy(() -> Pgn.read("1. e4 { open")).hasMessage("A comment which is not closed");
    assertThatThrownBy(() -> Pgn.read("1. e4 (1. d4")).hasMessage("A variation which is not closed");
  }

  @Test
  public void writesMoveNumbersAfterCommentsAndVariations() {
    var tags = new LinkedHashMap<String, String>();
    tags.put("White", "A");
    String pgn = Pgn.write(tags, List.of(
        new Pgn.WrittenMove("e4", "[%eval 0.30]", null),
        new Pgn.WrittenMove("f6?", "[%eval 0.90] Mistake. e5 was best.", "e5"),
        new Pgn.WrittenMove("d4", null, null),
        new Pgn.WrittenMove("g5??", null, null),
        new Pgn.WrittenMove("Qh5#", null, null)
    ), "1-0", 1, true);
    assertThat(pgn).isEqualTo("""
        [White "A"]

        1. e4 { [%eval 0.30] } 1... f6? { [%eval 0.90] Mistake. e5 was best. }
        ( 1... e5 ) 2. d4 g5?? 3. Qh5# 1-0
        """);
  }

  @Test
  public void translatesBetweenSanAndUciByTheLegalMoves() {
    // White knights on b1 and f3 can both go to d2, rooks on a1 and e1 can't both reach d1
    var board = new Board("4k3/8/8/8/8/5N2/4P3/RN2K2R w KQ - 0 1",
        List.of("b1d2", "f3d2", "e1g1", "a1b1", "e2e4", "h1h8"), false);
    assertThat(board.uci("Nbd2")).isEqualTo("b1d2");
    assertThat(board.uci("Nfd2")).isEqualTo("f3d2");
    assertThat(board.uci("O-O")).isEqualTo("e1g1");
    assertThat(board.uci("e4")).isEqualTo("e2e4");
    assertThatThrownBy(() -> board.uci("Nd2")).hasMessageStartingWith("Ambiguous move Nd2");
    assertThatThrownBy(() -> board.uci("Qd1")).hasMessageStartingWith("Illegal move Qd1");
    assertThat(board.san("b1d2")).isEqualTo("Nbd2");
    assertThat(board.san("e1g1")).isEqualTo("O-O");
    assertThat(board.san("h1h8")).isEqualTo("Rh8");
  }

}
