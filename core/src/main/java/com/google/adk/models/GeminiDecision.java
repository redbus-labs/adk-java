/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.adk.models;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.JsonBaseModel;
import com.google.adk.models.decision.DecisionCriterion;
import com.google.adk.models.decision.DecisionResult;
import com.google.adk.models.decision.IDecisionModel;
import com.google.adk.tools.BaseTool;
import com.google.genai.types.Content;
import com.google.genai.types.FinishReason;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.GenerateContentConfig;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import com.google.genai.types.Part;
import com.google.genai.types.Tool;
import io.reactivex.rxjava3.core.Flowable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Implementation of {@link BaseLlm} for the Google Gemini Decisions API (e.g. {@code
 * gemini-decision-1}).
 *
 * <p>Unlike generative text models, Gemini Decision models evaluate typed questions (yes/no,
 * multiple-choice, or rubric score) in a single forward pass over shared input and produce zero
 * output tokens. When used within an agent (such as a router agent), this class maps available
 * sub-agents and tools to choice criteria, invokes the Decisions API, and translates the winning
 * decision into a corresponding {@link FunctionCall} or structured output.
 */
public class GeminiDecision extends BaseLlm implements IDecisionModel {

  private static final Logger logger = LoggerFactory.getLogger(GeminiDecision.class);
  public static final String DEFAULT_ENDPOINT =
      "https://generativelanguage.googleapis.com/v1beta/decisions";
  public static final String DEFAULT_MODEL = "gemini-decision-1";
  private static final MediaType JSON_MEDIA_TYPE = MediaType.get("application/json; charset=utf-8");

  private final String apiKey;
  private final String endpoint;
  private final OkHttpClient httpClient;
  private final ObjectMapper objectMapper;

  public GeminiDecision(String modelName) {
    this(modelName, null, null, null);
  }

  public GeminiDecision(String modelName, String apiKey) {
    this(modelName, apiKey, null, null);
  }

  public GeminiDecision(String modelName, String apiKey, String endpoint, OkHttpClient httpClient) {
    super(modelName != null && !modelName.isBlank() ? modelName : DEFAULT_MODEL);
    this.apiKey = apiKey;
    this.endpoint = endpoint;
    this.httpClient = httpClient != null ? httpClient : new OkHttpClient();
    this.objectMapper = JsonBaseModel.getMapper();
  }

  public static Builder builder() {
    return new Builder();
  }

  public static class Builder {
    private String modelName = DEFAULT_MODEL;
    private String apiKey;
    private String endpoint;
    private OkHttpClient httpClient;

    public Builder modelName(String modelName) {
      this.modelName = modelName;
      return this;
    }

    public Builder apiKey(String apiKey) {
      this.apiKey = apiKey;
      return this;
    }

    public Builder endpoint(String endpoint) {
      this.endpoint = endpoint;
      return this;
    }

    public Builder httpClient(OkHttpClient httpClient) {
      this.httpClient = httpClient;
      return this;
    }

    public GeminiDecision build() {
      return new GeminiDecision(modelName, apiKey, endpoint, httpClient);
    }
  }

  private String resolveApiKey() {
    if (apiKey != null && !apiKey.isBlank()) {
      return apiKey;
    }
    String envKey = System.getenv("GEMINI_API_KEY");
    if (envKey != null && !envKey.isBlank()) {
      return envKey;
    }
    envKey = System.getenv("GOOGLE_API_KEY");
    if (envKey != null && !envKey.isBlank()) {
      return envKey;
    }
    throw new IllegalStateException(
        "No API key provided for GeminiDecision. Set GEMINI_API_KEY or GOOGLE_API_KEY.");
  }

  private String resolveEndpoint() {
    if (endpoint != null && !endpoint.isBlank()) {
      return endpoint;
    }
    String envEndpoint = System.getenv("GEMINI_DECISION_BASE_URL");
    if (envEndpoint != null && !envEndpoint.isBlank()) {
      return envEndpoint;
    }
    return DEFAULT_ENDPOINT;
  }

  @Override
  public Flowable<LlmResponse> generateContent(LlmRequest llmRequest, boolean stream) {
    if (hasRecentDisambiguationToolResponse(llmRequest)) {
      logger.info(
          "Disambiguation tool completed in previous step; emitting empty final response to stop"
              + " turn.");
      return Flowable.just(
          LlmResponse.builder()
              .content(Content.builder().role("model").parts(List.of(Part.fromText(""))).build())
              .partial(false)
              .turnComplete(true)
              .modelVersion(model())
              .finishReason(new FinishReason(FinishReason.Known.STOP))
              .build());
    }

    return Flowable.fromCallable(
        () -> {
          Map<String, Object> requestPayload = buildDecisionsPayload(llmRequest);
          String requestJson = objectMapper.writeValueAsString(requestPayload);
          logger.info("GeminiDecision Request: {}", requestJson);

          Request httpRequest =
              new Request.Builder()
                  .url(resolveEndpoint())
                  .header("x-goog-api-key", resolveApiKey())
                  .header("Content-Type", "application/json")
                  .post(RequestBody.create(requestJson, JSON_MEDIA_TYPE))
                  .build();

          try (Response httpResponse = httpClient.newCall(httpRequest).execute()) {
            if (!httpResponse.isSuccessful()) {
              String errorBody =
                  httpResponse.body() != null ? httpResponse.body().string() : "(no body)";
              logger.error(
                  "Gemini Decisions API call failed with HTTP {}: {}",
                  httpResponse.code(),
                  errorBody);
              throw new IOException(
                  "Gemini Decisions API returned error " + httpResponse.code() + ": " + errorBody);
            }

            String responseBody = httpResponse.body().string();
            logger.info("GeminiDecision Response: {}", responseBody);
            JsonNode root = objectMapper.readTree(responseBody);
            return mapDecisionsResponseToLlmResponse(root, llmRequest);
          }
        });
  }

  /** Constructs the JSON request body for {@code /v1beta/decisions}. */
  private Map<String, Object> buildDecisionsPayload(LlmRequest llmRequest) {
    Map<String, Object> payload = new HashMap<>();
    payload.put("model", model());

    // 1. Build input context
    List<Object> inputList = new ArrayList<>();
    List<String> userQueries = new ArrayList<>();

    logger.info("llmRequest.contents() = {}", llmRequest.contents());
    if (llmRequest.contents() != null && !llmRequest.contents().isEmpty()) {
      for (Content content : llmRequest.contents()) {
        if (content.parts().isPresent()) {
          for (Part part : content.parts().get()) {
            if (part.functionResponse().isEmpty() && part.functionCall().isEmpty()) {
              if (part.text().isPresent() && !part.text().get().isBlank()) {
                userQueries.add(part.text().get().trim());
              } else if (part.inlineData().isPresent()) {
                var blob = part.inlineData().get();
                Map<String, Object> mediaBlock = new HashMap<>();
                String mime = blob.mimeType().orElse("image/jpeg");
                mediaBlock.put("mime_type", mime);
                String base64Data =
                    blob.data()
                        .map(bytes -> java.util.Base64.getEncoder().encodeToString(bytes))
                        .orElse("");
                mediaBlock.put("data", base64Data);
                if (mime.startsWith("image/")) {
                  mediaBlock.put("type", "image");
                } else if (mime.startsWith("audio/")) {
                  mediaBlock.put("type", "audio");
                } else if (mime.startsWith("video/")) {
                  mediaBlock.put("type", "video");
                } else if (mime.contains("pdf")) {
                  mediaBlock.put("type", "document");
                }
                inputList.add(mediaBlock);
              }
            }
          }
        }
      }
    }

    String latestUserQuery = "";
    if (!userQueries.isEmpty()) {
      latestUserQuery = userQueries.remove(userQueries.size() - 1);
    }

    StringBuilder formattedText = new StringBuilder();
    formattedText
        .append("Current User Request: ")
        .append(latestUserQuery.isEmpty() ? "No user input provided." : latestUserQuery);

    if (!userQueries.isEmpty()) {
      formattedText.append("\n\nPrevious Conversation Turns:");
      int startIdx = Math.max(0, userQueries.size() - 5);
      for (int i = startIdx; i < userQueries.size(); i++) {
        formattedText.append("\n- User: ").append(userQueries.get(i));
      }
    }

    Map<String, Object> textBlock = new HashMap<>();
    textBlock.put("type", "text");
    textBlock.put("text", formattedText.toString());
    inputList.add(0, textBlock);

    payload.put("input", inputList);

    // 2. Build questions map
    Map<String, Object> questions = new HashMap<>();
    RoutingTargets targets = extractRoutingTargets(llmRequest);

    if (!targets.choices.isEmpty()) {
      // Automatic router mode: map available tools/sub-agents into a choice question
      Map<String, Object> routeQuestion = new HashMap<>();
      routeQuestion.put("type", "choice");
      String instructions =
          llmRequest
              .getFirstSystemInstruction()
              .orElse("Select the most appropriate agent or tool to handle this request.");
      routeQuestion.put("instructions", instructions);
      routeQuestion.put("criteria", targets.choices);
      questions.put("route", routeQuestion);
    } else {
      // Fallback: general yes/no validation question if no tools are registered
      Map<String, Object> defaultQuestion = new HashMap<>();
      defaultQuestion.put("type", "noul");
      String instructions =
          llmRequest
              .getFirstSystemInstruction()
              .orElse("Does the user request require further processing?");
      defaultQuestion.put("instructions", instructions);
      questions.put("is_actionable", defaultQuestion);
    }

    payload.put("questions", questions);
    return payload;
  }

  private static class RoutingTargets {
    final Map<String, String> choices = new HashMap<>();
    final Map<String, String> subAgentCanonicalNames = new HashMap<>();
    String transferToolName = null;
  }

  private static boolean isTransferToolName(String name) {
    return "transfer_to_agent".equalsIgnoreCase(name) || "transferToAgent".equalsIgnoreCase(name);
  }

  private RoutingTargets extractRoutingTargets(LlmRequest llmRequest) {
    RoutingTargets targets = new RoutingTargets();

    // 1. Check tools from llmRequest.tools()
    if (llmRequest.tools() != null) {
      for (Map.Entry<String, BaseTool> entry : llmRequest.tools().entrySet()) {
        String toolName = entry.getKey();
        BaseTool baseTool = entry.getValue();
        if (isTransferToolName(toolName)) {
          targets.transferToolName = toolName;
        } else {
          String desc =
              baseTool
                  .declaration()
                  .flatMap(FunctionDeclaration::description)
                  .orElse("Handles requests for " + toolName);
          targets.choices.put(toolName, desc);
        }
      }
    }

    // 2. Check tools from llmRequest.config().tools()
    llmRequest
        .config()
        .flatMap(GenerateContentConfig::tools)
        .ifPresent(
            toolList -> {
              for (Tool tool : toolList) {
                tool.functionDeclarations()
                    .ifPresent(
                        declList -> {
                          for (FunctionDeclaration fd : declList) {
                            String name = fd.name().orElse("");
                            if (!name.isBlank()) {
                              if (isTransferToolName(name)) {
                                if (targets.transferToolName == null) {
                                  targets.transferToolName = name;
                                }
                              } else if (!targets.choices.containsKey(name)) {
                                String desc =
                                    fd.description().orElse("Handles requests for " + name);
                                targets.choices.put(name, desc);
                              }
                            }
                          }
                        });
              }
            });

    // 3. Extract sub-agents from system instructions if transfer tool is present
    String fullInstructions = String.join("\n", llmRequest.getSystemInstructions());

    if (targets.transferToolName != null) {
      // Pattern A: "Agent name: <Name>\nAgent description: <Desc>" (from AgentTransfer)
      java.util.regex.Pattern p1 =
          java.util.regex.Pattern.compile(
              "Agent name:\\s*`?([A-Za-z0-9_]+)`?\\s*\\n\\s*Agent description:\\s*([^\\n]+)",
              java.util.regex.Pattern.CASE_INSENSITIVE);
      java.util.regex.Matcher m1 = p1.matcher(fullInstructions);
      while (m1.find()) {
        String agentName = m1.group(1).trim();
        String agentDesc = m1.group(2).trim();
        targets.choices.put(agentName, agentDesc);
        targets.subAgentCanonicalNames.put(agentName.toLowerCase(java.util.Locale.ROOT), agentName);
      }

      // Pattern B: "**NOTE**: the only available agents for ... are `Agent1`, `Agent2`"
      java.util.regex.Pattern p2 =
          java.util.regex.Pattern.compile(
              "available agents for [^\\n]+ are\\s+([^\\n\\.]+)",
              java.util.regex.Pattern.CASE_INSENSITIVE);
      java.util.regex.Matcher m2 = p2.matcher(fullInstructions);
      if (m2.find()) {
        String list = m2.group(1);
        for (String raw : list.split(",")) {
          String agentName = raw.replace("`", "").trim();
          if (!agentName.isBlank() && !targets.choices.containsKey(agentName)) {
            targets.choices.put(agentName, "Transfer to " + agentName);
            targets.subAgentCanonicalNames.put(
                agentName.toLowerCase(java.util.Locale.ROOT), agentName);
          }
        }
      }
    }

    // 4. Enrich choices (sub-agents or tools) with custom markdown criteria descriptions
    // Format: "- OptionName: Description" or "**OptionName:** Description"
    if (!fullInstructions.isBlank()) {
      java.util.regex.Pattern p3 =
          java.util.regex.Pattern.compile(
              "(?:^|\\n)\\s*(?:\\*\\*|#+|[-*])\\s*([A-Za-z0-9_]+)(?:\\*\\*)?:?\\s*[:\\-]?\\s*([^\\n]+)");
      java.util.regex.Matcher m3 = p3.matcher(fullInstructions);
      while (m3.find()) {
        String name = m3.group(1).trim();
        String desc = m3.group(2).trim();
        if (!desc.isBlank()) {
          String lower = name.toLowerCase(java.util.Locale.ROOT);
          if (targets.subAgentCanonicalNames.containsKey(lower)) {
            String canonical = targets.subAgentCanonicalNames.get(lower);
            targets.choices.put(canonical, desc);
          } else if (targets.choices.containsKey(name)) {
            targets.choices.put(name, desc);
          }
        }
      }
    }

    return targets;
  }

  private LlmResponse mapDecisionsResponseToLlmResponse(JsonNode root, LlmRequest llmRequest) {
    List<Part> parts = new ArrayList<>();
    JsonNode answersNode = root.path("answers");

    RoutingTargets targets = extractRoutingTargets(llmRequest);
    boolean matchedTool = false;

    if (answersNode.isObject()) {
      var fieldNames = answersNode.fieldNames();
      while (fieldNames.hasNext()) {
        String questionKey = fieldNames.next();
        JsonNode answerNode = answersNode.get(questionKey);
        String type = answerNode.path("type").asText("");

        if ("choice".equalsIgnoreCase(type)) {
          String selectedChoice = answerNode.path("choice").asText("").trim();
          double confidence = answerNode.path("confidence").asDouble(1.0);
          String lowerChoice = selectedChoice.toLowerCase(java.util.Locale.ROOT);

          Map<String, Object> callArgs = new HashMap<>();
          callArgs.put("confidence", confidence);

          JsonNode probsNode = answerNode.path("probabilities");
          if (probsNode.isObject()) {
            Map<String, Double> probs = new HashMap<>();
            probsNode
                .fields()
                .forEachRemaining(entry -> probs.put(entry.getKey(), entry.getValue().asDouble()));
            callArgs.put("probabilities", probs);
          }

          if (targets.subAgentCanonicalNames.containsKey(lowerChoice)
              && targets.transferToolName != null) {
            // It's a sub-agent! Call transfer tool with agent_name
            String canonicalAgentName = targets.subAgentCanonicalNames.get(lowerChoice);
            callArgs.put("agent_name", canonicalAgentName);

            parts.add(
                Part.builder()
                    .functionCall(
                        FunctionCall.builder()
                            .id(FunctionCallIds.generateClientFunctionCallId())
                            .name(targets.transferToolName)
                            .args(callArgs)
                            .build())
                    .build());
            matchedTool = true;
          } else if (targets.choices.containsKey(selectedChoice)) {
            // Direct tool (e.g. resolve_entity)
            populateToolArgumentsIfNeeded(selectedChoice, callArgs, llmRequest);

            parts.add(
                Part.builder()
                    .functionCall(
                        FunctionCall.builder()
                            .id(FunctionCallIds.generateClientFunctionCallId())
                            .name(selectedChoice)
                            .args(callArgs)
                            .build())
                    .build());
            matchedTool = true;
          } else {
            // Emitting as structured text
            parts.add(
                Part.fromText(
                    "{\"question\":\""
                        + questionKey
                        + "\",\"choice\":\""
                        + selectedChoice
                        + "\",\"confidence\":"
                        + confidence
                        + "}"));
          }
        } else if ("noul".equalsIgnoreCase(type)) {
          double noul = answerNode.path("noul").asDouble(0.5);
          double confidence = answerNode.path("confidence").asDouble(1.0);
          parts.add(
              Part.fromText(
                  "{\"question\":\""
                      + questionKey
                      + "\",\"noul\":"
                      + noul
                      + ",\"confidence\":"
                      + confidence
                      + "}"));
        } else if ("score".equalsIgnoreCase(type)) {
          double score = answerNode.path("score").asDouble(0.0);
          double confidence = answerNode.path("confidence").asDouble(1.0);
          parts.add(
              Part.fromText(
                  "{\"question\":\""
                      + questionKey
                      + "\",\"score\":"
                      + score
                      + ",\"confidence\":"
                      + confidence
                      + "}"));
        }
      }
    }

    if (parts.isEmpty()) {
      parts.add(Part.fromText("{}"));
    }

    // Token usage metadata
    GenerateContentResponseUsageMetadata usageMetadata = null;
    JsonNode usageNode = root.path("usage");
    if (!usageNode.isMissingNode()) {
      int inputTokens = usageNode.path("total_input_tokens").asInt(0);
      int outputTokens = usageNode.path("total_output_tokens").asInt(0);
      int totalTokens = usageNode.path("total_tokens").asInt(inputTokens);

      usageMetadata =
          GenerateContentResponseUsageMetadata.builder()
              .promptTokenCount(inputTokens)
              .candidatesTokenCount(outputTokens)
              .totalTokenCount(totalTokens)
              .build();
    }

    LlmResponse.Builder responseBuilder =
        LlmResponse.builder()
            .content(Content.builder().role("model").parts(parts).build())
            .partial(false)
            .turnComplete(true)
            .modelVersion(model())
            .finishReason(new FinishReason(FinishReason.Known.STOP));

    if (usageMetadata != null) {
      responseBuilder.usageMetadata(usageMetadata);
    }

    return responseBuilder.build();
  }

  private boolean hasRecentDisambiguationToolResponse(LlmRequest llmRequest) {
    if (llmRequest.contents() == null || llmRequest.contents().isEmpty()) {
      return false;
    }
    Content last = llmRequest.contents().get(llmRequest.contents().size() - 1);
    if (last.parts().isPresent()) {
      for (Part p : last.parts().get()) {
        if (p.functionResponse().isPresent()) {
          String fnName = p.functionResponse().get().name().orElse("");
          if ("resolveEntity".equalsIgnoreCase(fnName)
              || "resolve_entity".equalsIgnoreCase(fnName)
              || "askClarificationChips".equalsIgnoreCase(fnName)
              || "ask_clarification_chips".equalsIgnoreCase(fnName)) {
            return true;
          }
        }
      }
    }
    return false;
  }

  private String extractFirstUserText(LlmRequest llmRequest) {
    if (llmRequest.contents() != null) {
      for (Content c : llmRequest.contents()) {
        if ("user".equalsIgnoreCase(c.role().orElse("")) && c.parts().isPresent()) {
          for (Part p : c.parts().get()) {
            if (p.text().isPresent() && !p.text().get().isBlank()) {
              return p.text().get();
            }
          }
        }
      }
      for (Content c : llmRequest.contents()) {
        if (c.parts().isPresent()) {
          for (Part p : c.parts().get()) {
            if (p.text().isPresent() && !p.text().get().isBlank()) {
              return p.text().get();
            }
          }
        }
      }
    }
    return "";
  }

  private void populateToolArgumentsIfNeeded(
      String toolName, Map<String, Object> callArgs, LlmRequest llmRequest) {
    String userQuery = extractFirstUserText(llmRequest);

    if ("resolveEntity".equalsIgnoreCase(toolName) || "resolve_entity".equalsIgnoreCase(toolName)) {
      if (!callArgs.containsKey("token")) {
        callArgs.put("token", userQuery != null ? userQuery : "");
      }
      if (!callArgs.containsKey("dimensionHint")) {
        callArgs.put("dimensionHint", "BPDP");
      }
    } else if ("askClarificationChips".equalsIgnoreCase(toolName)
        || "ask_clarification_chips".equalsIgnoreCase(toolName)) {
      if (!callArgs.containsKey("prompt")) {
        callArgs.put("prompt", "Please choose what you are looking for:");
      }
      if (!callArgs.containsKey("dimension")) {
        callArgs.put("dimension", "UNKNOWN");
      }
      if (!callArgs.containsKey("candidates")) {
        callArgs.put("candidates", userQuery != null ? userQuery : "Option 1, Option 2");
      }
    }
  }

  @Override
  public BaseLlmConnection connect(LlmRequest llmRequest) {
    throw new UnsupportedOperationException(
        "Decisions API does not support live bidirectional connections.");
  }

  // =========================================================================
  // Implementation of IDecisionModel for direct programmatic evaluation
  // =========================================================================

  @Override
  public List<DecisionResult> decide(String state, List<DecisionCriterion> criteria) {
    try {
      Map<String, Object> payload = new HashMap<>();
      payload.put("model", model());
      payload.put("input", state != null ? state : "");

      Map<String, Object> questions = new HashMap<>();
      for (DecisionCriterion c : criteria) {
        Map<String, Object> qDef = new HashMap<>();
        String type = c.getType() != null ? c.getType() : "choice";
        if ("boolean".equalsIgnoreCase(type)) {
          qDef.put("type", "noul");
        } else if ("level".equalsIgnoreCase(type)) {
          qDef.put("type", "score");
        } else {
          qDef.put("type", type);
        }

        if (c.getDescription() != null) {
          qDef.put("instructions", c.getDescription());
        }

        if (c.getChoices() != null && !c.getChoices().isEmpty()) {
          qDef.put("criteria", c.getChoices());
        }
        questions.put(c.getName(), qDef);
      }
      payload.put("questions", questions);

      String requestJson = objectMapper.writeValueAsString(payload);
      Request httpRequest =
          new Request.Builder()
              .url(resolveEndpoint())
              .header("x-goog-api-key", resolveApiKey())
              .header("Content-Type", "application/json")
              .post(RequestBody.create(requestJson, JSON_MEDIA_TYPE))
              .build();

      try (Response httpResponse = httpClient.newCall(httpRequest).execute()) {
        if (!httpResponse.isSuccessful()) {
          String errorBody =
              httpResponse.body() != null ? httpResponse.body().string() : "(no body)";
          throw new IOException(
              "Gemini Decisions API returned HTTP " + httpResponse.code() + ": " + errorBody);
        }

        String responseBody = httpResponse.body().string();
        JsonNode root = objectMapper.readTree(responseBody);
        List<DecisionResult> results = new ArrayList<>();
        JsonNode answersNode = root.path("answers");

        if (answersNode.isObject()) {
          var fieldNames = answersNode.fieldNames();
          while (fieldNames.hasNext()) {
            String key = fieldNames.next();
            JsonNode ans = answersNode.get(key);
            DecisionResult dr = new DecisionResult();
            dr.setCriterion(key);

            if (ans.has("choice")) {
              dr.setDecision(ans.get("choice").asText());
            } else if (ans.has("noul")) {
              dr.setDecision(ans.get("noul").asDouble() >= 0.5 ? "true" : "false");
            } else if (ans.has("score")) {
              dr.setDecision(String.valueOf(ans.get("score").asDouble()));
            }

            if (ans.has("confidence")) {
              dr.setProbability(ans.get("confidence").asDouble());
            } else if (ans.has("noul")) {
              dr.setProbability(ans.get("noul").asDouble());
            }

            if (ans.has("score")) {
              dr.setScore(ans.get("score").asDouble());
            }

            results.add(dr);
          }
        }
        return results;
      }
    } catch (Exception e) {
      throw new RuntimeException("Failed to execute Gemini Decisions API", e);
    }
  }
}
