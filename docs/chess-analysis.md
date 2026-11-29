# Chess analysis

The `apps/chess-analysis` module takes chess games in the Portable Game Notation (PGN), has
[Stockfish](https://stockfishchess.org) analyse and annotate every move, and then has a language model, run locally or
online, sum up what each side did well and badly, and what to improve. It is built with the
[HTTP inbox](http-inbox.md) and the [HTTP outbox](http-outbox.md): the analysis and the summary are each a request to
another system, sent by an at-least-once outbox, so a game posted is analysed and summed up even if a process stops
or a system is down for a while.

The app is two processes from the same native executable:

- **The application**, `chess-analysis`, with the state machine and its database, which takes the games and answers
  lookups.
- **The engine service**, `chess-analysis engine`, which runs where Stockfish is installed and analyses the games it is
  sent. It is stateless, and a backing service of the application, so it can be scaled, or given more CPUs, apart
  from it.

## Model

| Entity | Description |
|---|---|
| `Game` | A game posted to `POST /games`. Its transition from `Begin` sends it to the engine service, and the analysis received sends it to the language model. |
| `Analysis` | The requests of the analyses to the engine service, an outbox request `AtLeastOnce`. |
| `Summary` | The requests of the summaries to the language model, an outbox request `AtLeastOnce`. |

| State of a game | Meaning |
|---|---|
| `Analysing` | The game is sent to the engine service, or about to be, and waits for its analysis |
| `Summarising` | The game is analysed, and sent to the language model |
| `Summarised` | The game is analysed and summed up |
| `Analysed` | The game is analysed, and not summed up, as no language model is configured |
| `Refused` | The engine service refused the game, e.g. for an illegal move, with the warning `Analysis refused` |

An analysis or a summary is sent again, after a backoff, until it is answered or its attempts run out: a day for an
analysis, six hours for a summary. Analysing and summing up a game can be repeated, so a request sent twice, e.g. as
its response was lost, does no harm. A request whose attempts run out, or which is refused for good, e.g. with a
wrong API key, is `Dead`, with the [severity](monitoring.md#severity) `Error`, and its game stays where it was; see
[redispatching](http-outbox.md#redispatching-an-accepted-or-dead-request).

The [state diagram](diagrams.md#state-diagrams-of-entity-types) is generated from the model, with a language model
configured. Hover over the name of an event for its details.

`Game`:

<object data="../images/com.github.thxmasj.backend.chess.Game.svg" type="image/svg+xml"></object>

[Open the diagram in full size](images/com.github.thxmasj.backend.chess.Game.svg)

The entity types, with those of the HTTP inbox and outbox, and how they relate through triggers:

<object data="../images/com.github.thxmasj.backend.chess.er.svg" type="image/svg+xml"></object>

[Open the diagram in full size](images/com.github.thxmasj.backend.chess.er.svg)

## Endpoints

The application:

| Endpoint | Description |
|---|---|
| `POST /games` | Takes one game in PGN, of at most 64 KB and 600 half-moves, and answers `202 Accepted` with its id, and where to look it up in `Location`, e.g. `/games/0198...`. Text which isn't one game in PGN is answered with `400 Bad Request`. |
| `GET /games/{id}` | The game as JSON: its `status`, as the state above, its `tags`, its `moves` with the evaluation and classification of each, the `white` and `black` play, the `annotatedPgn`, and the `summary` in Markdown, as far as they are done. |
| `GET /games/{id}/pgn` | The annotated game in PGN, or `409 Conflict` if it isn't analysed. |
| `GET /health` | Responds `200 OK` as long as the process is able to serve HTTP. It does not involve the database. |

The engine service:

| Endpoint | Description |
|---|---|
| `POST /analyses` | Analyses the game in PGN of the request and answers with the analysis as JSON, `422 Unprocessable Content` with the `error` if it isn't one game or has an illegal move, or `503 Service Unavailable` if it is analysing as many games as it may at once. |
| `GET /health` | Responds `200 OK` as long as the process is able to serve HTTP. |

For example, with the app running as in [Running](#running):

```shell
curl -i --data-binary @game.pgn http://localhost:8080/games
curl -s http://localhost:8080/games/0198... | jq -r .summary
curl -s http://localhost:8080/games/0198.../pgn
```

## Analysis

The engine service starts a Stockfish process for each game, and talks to it by the Universal Chess Interface (UCI).
Every position of the game is searched to the same depth, single-threaded unless configured otherwise, so a game is
analysed the same way every time. The legal moves of every position are given by the engine too, so the moves of the
PGN are checked and translated to the engine's notation without a move generator of the app's own. A game may start
from a position of its own, by the tags `SetUp` and `FEN`.

A move is judged by how much it lowers the chance of winning of the side making it, from the evaluation of the
position before it, which is that of the best move, to the evaluation of the position after it. The chance of
winning is calculated from the centipawns as Lichess does, and the moves are classified the same way:

| Classification | Chance of winning lost | In the PGN |
|---|---|---|
| `Best` | None, the engine's best move | |
| `Good` | Less than 5 percentage points | |
| `Inaccuracy` | 5 or more | `?!` |
| `Mistake` | 10 or more | `?` |
| `Blunder` | 15 or more | `??` |

Every move of the annotated game has the evaluation after it in a comment, e.g. `{ [%eval 0.35] }` or
`{ [%eval #-3] }` in pawns from white's side, which chess GUIs and Lichess show as a graph, and every inaccuracy,
mistake and blunder the best move as a variation. The tag `Annotator` tells the engine and depth. For each side the
analysis has the number of inaccuracies, mistakes and blunders, the average centipawn loss, and the accuracy, the mean
of the accuracy of the moves as Lichess calculates it.

The engine image has Stockfish 19, the latest release, as the universal Linux executable of the release, which
chooses the fastest code the CPU supports when it starts. It is downloaded when the image is built and verified by the
SHA-256 digest GitHub gives of the release asset. Locally, the engine service uses `stockfish` on the path, e.g. from
`brew install stockfish`, or `STOCKFISH_PATH`.

## Summaries

Once a game is analysed, the language model is asked to sum it up for the players, with an overview, what went well,
what went wrong and what to improve, from the analysis: the tags, the play of each side, the inaccuracies, mistakes
and blunders with the best moves, and the annotated game. The summary is in Markdown, in the language configured.

Two APIs are supported, by `LLM_API`:

| `LLM_API` | API | For |
|---|---|---|
| `anthropic` | The Messages API of Anthropic | Claude, online. The model defaults to `claude-opus-5-5`. |
| `openai` | The Chat Completions API | Models run locally, by e.g. [Ollama](https://ollama.com), llama.cpp, LM Studio or vLLM, and providers online that offer the API |

The requests are stored in the event log, as every outbox request is, and an at-least-once request can't be
[masked](http-outbox.md#masking), so the API key isn't in them: the HTTP client of the outbox adds it as each request is
sent, as `x-api-key` for Anthropic and `Authorization: Bearer` for the Chat Completions API. A request to a model that
offers them asks for the server-side fallbacks of the Messages API, so that a request the model declines is run again on
another model in the same call; a summary still declined says so. The reasoning a local model may give in `<think>`
tags is left out of the summary.

Without `LLM_API`, the games are analysed and not summed up.

## Running

Requires Docker (or Podman) with Compose. From the `apps/chess-analysis` directory:

```shell
docker compose up --build
```

Compose starts a SQL Server database, provisions a database and login for the app, runs the schema migration as a
one-off process, and starts the engine service and the application, on [http://localhost:8080](http://localhost:8080).
Without more, the games are analysed but not summed up. To sum them up with Claude:

```shell
export LLM_API=anthropic LLM_API_KEY=...
docker compose up --build
```

or with a model run locally by Ollama on the host, which Docker Desktop and Podman reach as `host.docker.internal`
(with Docker Engine on Linux, use the address of the `docker0` bridge, e.g. `172.17.0.1`, and let Ollama listen on it):

```shell
ollama pull qwen3:14b
export LLM_API=openai LLM_URL=http://host.docker.internal:11434/v1 LLM_MODEL=qwen3:14b
docker compose up --build
```

The images can also be built alone, from the repository root:

```shell
docker build -f apps/chess-analysis/Dockerfile --target app -t tits-chess-analysis .
docker build -f apps/chess-analysis/Dockerfile --target engine -t tits-chess-analysis-engine .
```

As for the [hello world demo](hello-world.md#running), `--build-arg NATIVE_IMAGE_OPTS=-Ob` builds a less optimized
image quicker.

The application without native compilation is an ordinary Maven module. `ChessAnalysisTest` runs it against the test
database the build uses (see `bin/start-mssql.sh`), with stubs of the engine service and of a local language model,
and `AnalyserTest` analyses games with Stockfish, if it is installed.

### Configuration

The application is configured by environment variables, those of the database as for the
[hello world demo](hello-world.md#configuration), with `DATABASE_SCHEMA` defaulting to `chess_analysis`, and:

| Variable | Default | Description |
|---|---|---|
| `PORT` | `8080` | Port to serve HTTP on |
| `ENGINE_URL` | | Base URI of the engine service, e.g. `http://engine:8080` |
| `ANALYSIS_TIMEOUT_SECONDS` | `600` | The longest an analysis may take, after which it is sent again |
| `LLM_API` | | `anthropic` or `openai`, see [Summaries](#summaries), or none for no summaries |
| `LLM_URL` | `https://api.anthropic.com` for `anthropic` | Base URI of the API, e.g. `http://localhost:11434/v1` for Ollama |
| `LLM_MODEL` | `claude-opus-5-5` for `anthropic` | The model |
| `LLM_API_KEY` | | The API key, required for `anthropic` |
| `LLM_MAX_TOKENS` | `16000` | The most tokens of a summary |
| `SUMMARY_LANGUAGE` | `English` | The language of the summaries, e.g. `Norwegian` |
| `SUMMARY_TIMEOUT_SECONDS` | `300` | The longest a summary may take, after which it is requested again |

The engine service is configured by:

| Variable | Default | Description |
|---|---|---|
| `PORT` | `8080` | Port to serve HTTP on |
| `STOCKFISH_PATH` | `stockfish` | The executable of Stockfish, `/stockfish` in the image |
| `ENGINE_DEPTH` | `18` | The depth every position is searched to |
| `ENGINE_THREADS` | `1` | The threads of each engine. More than one makes an analysis faster, but not repeatable. |
| `ENGINE_HASH_MB` | `64` | The size of the hash table of each engine, in megabytes |
| `ENGINE_CONCURRENCY` | `1` | How many games are analysed at once, each by an engine of its own |
| `ENGINE_TIMEOUT_SECONDS` | `540` | The longest an analysis may take, after which its engine is stopped |

## Gaps

- **No backoffice.** Unlike the other apps, it has no [backoffice](backoffice.md) of its own yet. `Games.model()`
  gives its entity types for one.
- **SQL Server only.** Like the hello world demo, the app is configured for SQL Server, so the PostgreSQL builds leave it
  out.
- **No lists of games.** A game is looked up by its id only, which only the client posting it is told. There are no
  users, and no authorization: anyone who can reach the app can post games and look them up by their ids.
- **The time of the analysis is not bounded by the game.** A long game at a high depth can take minutes, which the
  timeouts must allow for. The engine service answers `503` when it is busy, which the outbox sends again after the
  backoff, rather than queueing the games.
- **A low depth misjudges deep combinations.** A move is judged by the evaluations of the positions before and after
  it, each searched to the same depth, so a sacrifice whose point lies beyond the depth can be taken for a blunder,
  e.g. Morphy's `15. Bxd7+` in the Opera Game at depth 10. The default depth, 18, finds most of them.
- **Unknown games are bad requests.** A lookup of a game which doesn't exist is answered with `400 Bad Request`, as
  the HTTP inbox answers a request for an entity which doesn't exist, where `404 Not Found` would be expected.
- **Some PGN is not read.** Several tags on one line, and the moves of the variations, are not read: the variations
  are skipped, and only the main line is analysed.
