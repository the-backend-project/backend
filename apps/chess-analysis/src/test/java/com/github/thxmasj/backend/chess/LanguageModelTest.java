package com.github.thxmasj.backend.chess;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.thxmasj.backend.chess.LanguageModel.Summary;
import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.http.Headers;
import com.github.thxmasj.backend.http.HttpResponse;
import java.net.URI;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

public class LanguageModelTest {

  private static final Analysis analysis = new Analysis(
      "Stockfish 19", 18, Map.of("White", "A", "Black", "B"), "1-0", List.of(),
      new Analysis.Side(95, 10, 0, 0, 0), new Analysis.Side(95, 10, 0, 0, 0), "1. e4 1-0\n", null
  );

  @Test
  public void theMessagesApiOfAnthropicIsAskedWithTheKeyOutsideTheMessage() {
    var model = Config.model(Map.of("LLM_API", "anthropic", "LLM_API_KEY", "secret"));
    assertThat(model.uri()).isEqualTo(URI.create("https://api.anthropic.com"));
    assertThat(model.model()).isEqualTo("claude-opus-5-5");
    assertThat(model.credentials()).isEqualTo(Headers.of("x-api-key", "secret"));

    var request = model.request(analysis);
    assertThat(request.uri()).isEqualTo(URI.create("https://api.anthropic.com/v1/messages"));
    assertThat(request.headerValue("anthropic-version")).isEqualTo("2026-10-21");
    assertThat(request.headers().contains("x-api-key")).isFalse();
    JsonNode body = DataType.objectMapper.readTree(request.body());
    assertThat(body.path("model").asString()).isEqualTo("claude-opus-5-5");
    assertThat(body.path("fallbacks").asString()).isEqualTo("default");
    assertThat(body.path("system").asString()).contains("chess coach").contains("in English");
    assertThat(body.path("messages").path(0).path("content").asString())
        .contains("White A").contains("Neither side made an inaccuracy").contains("1. e4 1-0");
    assertThat(request.body()).doesNotContain("secret");
  }

  @Test
  public void theTextOfTheResponseIsTheSummary() {
    var model = new LanguageModel(LanguageModel.Anthropic, URI.create("https://api.anthropic.com"), "claude-opus-5-5", "k", "English", 100);
    assertThat(model.parse(response(200, """
        {"model": "claude-opus-5-5", "stop_reason": "end_turn",
         "content": [{"type": "thinking", "thinking": ""}, {"type": "text", "text": "A fine game."}]}
        """)).validValue()).isEqualTo(new Summary("claude-opus-5-5", "A fine game.", "end_turn"));
    assertThat(model.parse(response(200, """
        {"model": "claude-opus-5-5", "stop_reason": "refusal", "content": []}
        """)).validValue().text()).isEqualTo("The model declined to sum up the game.");
    assertThat(model.parse(response(529, "{}")).isInvalid()).isTrue();
    assertThat(LanguageModel.isTransient(529)).isTrue();
    assertThat(LanguageModel.isTransient(401)).isFalse();
  }

  private static HttpResponse<byte[]> response(int status, String body) {
    return new HttpResponse<>(status, "", Headers.of(), body.getBytes(UTF_8));
  }

}
