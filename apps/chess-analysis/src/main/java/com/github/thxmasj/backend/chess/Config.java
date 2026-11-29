package com.github.thxmasj.backend.chess;

import com.github.thxmasj.backend.core.database.DatabaseClient;
import java.net.URI;
import java.time.Duration;
import java.util.Map;

/// All configuration is read from environment variables. The application and the engine service are configured
/// apart, as they run apart: the application with its database, the engine where Stockfish is installed.
///
/// @param engine the base URI of the engine service, or null for `migrate`, which needs none
/// @param model  the language model summing up the games, or null if they are not summed up
public record Config(
    int port,
    DatabaseClient.Config database,
    String schema,
    String role,
    URI engine,
    Duration analysisTimeout,
    LanguageModel model,
    Duration summaryTimeout
) {

  public static Config fromEnvironment(Map<String, String> env) {
    String engine = env.get("ENGINE_URL");
    return new Config(
        Integer.parseInt(env.getOrDefault("PORT", "8080")),
        DatabaseClient.Config.fromEnvironment(env, "mssql"),
        env.getOrDefault("DATABASE_SCHEMA", "chess_analysis"),
        env.get("DATABASE_ROLE"),
        engine != null ? URI.create(engine) : null,
        Duration.ofSeconds(Long.parseLong(env.getOrDefault("ANALYSIS_TIMEOUT_SECONDS", "600"))),
        model(env),
        Duration.ofSeconds(Long.parseLong(env.getOrDefault("SUMMARY_TIMEOUT_SECONDS", "300")))
    );
  }

  /// The language model of the environment, or null if games are not summed up
  static LanguageModel model(Map<String, String> env) {
    String api = env.get("LLM_API");
    if (api == null || api.isBlank())
      return null;
    boolean anthropic = api.equals(LanguageModel.Anthropic);
    String uri = env.getOrDefault("LLM_URL", anthropic ? "https://api.anthropic.com" : null);
    String model = env.getOrDefault("LLM_MODEL", anthropic ? "claude-opus-5-5" : null);
    String key = env.get("LLM_API_KEY");
    if (uri == null)
      throw new IllegalArgumentException("Environment variable LLM_URL is required with LLM_API " + api);
    if (model == null)
      throw new IllegalArgumentException("Environment variable LLM_MODEL is required with LLM_API " + api);
    if (anthropic && (key == null || key.isBlank()))
      throw new IllegalArgumentException("Environment variable LLM_API_KEY is required with LLM_API " + api);
    return new LanguageModel(
        api,
        URI.create(uri),
        model,
        key == null || key.isBlank() ? null : key,
        env.getOrDefault("SUMMARY_LANGUAGE", "English"),
        Integer.parseInt(env.getOrDefault("LLM_MAX_TOKENS", "16000"))
    );
  }

  /// The configuration of the engine service
  public record Engine(int port, EngineService.Settings settings) {

    public static Engine fromEnvironment(Map<String, String> env) {
      return new Engine(
          Integer.parseInt(env.getOrDefault("PORT", "8080")),
          new EngineService.Settings(
              new Analyser.Settings(
                  env.getOrDefault("STOCKFISH_PATH", "stockfish"),
                  Integer.parseInt(env.getOrDefault("ENGINE_DEPTH", "18")),
                  Integer.parseInt(env.getOrDefault("ENGINE_THREADS", "1")),
                  Integer.parseInt(env.getOrDefault("ENGINE_HASH_MB", "64"))
              ),
              Integer.parseInt(env.getOrDefault("ENGINE_CONCURRENCY", "1")),
              Duration.ofSeconds(Long.parseLong(env.getOrDefault("ENGINE_TIMEOUT_SECONDS", "540")))
          )
      );
    }
  }

}
