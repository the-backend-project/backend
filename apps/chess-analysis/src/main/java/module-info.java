/// Analyses chess games with Stockfish and sums them up with a language model
module com.github.thxmasj.backend.chess {
  requires com.github.thxmasj.backend.database.mssql;
  requires com.github.thxmasj.backend.http.inbox;
  requires com.github.thxmasj.backend.http.outbox;
  requires io.netty.codec.http;
  requires java.net.http;

  exports com.github.thxmasj.backend.chess;
}
