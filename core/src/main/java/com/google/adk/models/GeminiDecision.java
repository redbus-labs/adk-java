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
import com.google.adk.flows.llmflows.FunctionCallIds;
import com.google.adk.models.decision.DecisionCriterion;
import com.google.adk.models.decision.DecisionResult;
import com.google.adk.models.decision.IDecisionModel;
import com.google.adk.tools.BaseTool;
import com.google.genai.types.Content;
import com.google.genai.types.CustomMetadata;
import com.google.genai.types.FinishReason;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import com.google.genai.types.Part;
import io.reactivex.rxjava3.core.Flowable;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import okhttp3.ConnectionPool;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Adapter for the Google Gemini Decisions API ("gemini-decision-1") at `/v1beta/decisions`.
 *
 * <p>The Decisions API evaluates typed questions (choice, noul, score) over multimodal input in a
 * single forward pass, generating strictly 0 output tokens.
 *
 * <p>This adapter operates in two modes:
 *
 * <ol>
 *   <li><b>Agent / BaseLlm mode:</b> Automatically maps candidate sub-agents and tools into typed
 *       choice questions and returns {@link FunctionCall}s with populated arguments.
 *   <li><b>Direct / IDecisionModel mode:</b> Programmatic evaluation of custom criteria maps
 *       returning structured {@link DecisionResult}s.
 * </ol>
 */
public class GeminiDecision extends BaseLlm implements IDecisionModel {

  public static final String DEFAULT_ENDPOINT =
      "https://generativelanguage.googleapis.com/v1beta/decisions";
  public static final String DEFAULT_MODEL = "gemini-decision-1";
  private static final MediaType JSON_MEDIA_TYPE =
      MediaType.parse("application/json; charset=utf-8");

  private static final Logger logger = LoggerFactory.getLogger(GeminiDecision.class);
  private static final ObjectMapper objectMapper = new ObjectMapper();

  // Shared connection pool and HTTP client for production efficiency
  private static final OkHttpClient DEFAULT_HTTP_CLIENT =
      new OkHttpClient.Builder()
          .connectTimeout(Duration.ofSeconds(15))
          .readTimeout(Duration.ofSeconds(20))
          .writeTimeout(Duration.ofSeconds(15))
          .connectionPool(new ConnectionPool(10, 5, TimeUnit.MINUTES))
          .build();

  private final String apiKey;
  private final String endpoint;
  private final OkHttpClient httpClient;

  public GeminiDecision(String modelName) {
    this(modelName, null, DEFAULT_ENDPOINT, DEFAULT_HTTP_CLIENT);
  }

  public GeminiDecision(String modelName, String apiKey) {
    this(modelName, apiKey, DEFAULT_ENDPOINT, DEFAULT_HTTP_CLIENT);
  }

  public GeminiDecision(String modelName, String apiKey, String endpoint) {
    this(modelName, apiKey, endpoint, DEFAULT_HTTP_CLIENT);
  }

  public GeminiDecision(String modelName, String apiKey, String endpoint, OkHttpClient httpClient) {
    super(modelName != null && !modelName.isBlank() ? modelName : DEFAULT_MODEL);
    this.apiKey = apiKey;
    this.endpoint = endpoint != null && !endpoint.isBlank() ? endpoint : DEFAULT_ENDPOINT;
    this.httpClient = httpClient != null ? httpClient : DEFAULT_HTTP_CLIENT;
  }

  public static Builder builder() {
    return new Builder();
  }

  public static class Builder {
    private String modelName = DEFAULT_MODEL;
    private String apiKey;
    private String endpoint = DEFAULT_ENDPOINT;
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
    String envKey = System.getenv("GOOGLE_API_KEY");
    if (envKey != null && !envKey.isBlank()) {
      return envKey;
    }
    envKey = System.getenv("GEMINI_API_KEY");
    if (envKey != null && !envKey.isBlank()) {
      return envKey;
    }
    return "";
  }

  private String resolveEndpoint() {
    String ep = endpoint != null && !endpoint.isBlank() ? endpoint : DEFAULT_ENDPOINT;
    if (!ep.contains("key=") && !resolveApiKey().isBlank()) {
      String separator = ep.contains("?") ? "&" : "?";
      return ep + separator + "key=" + resolveApiKey();
    }
    return ep;
  }

  // =========================================================================
  // BaseLlm Implementation
  // =========================================================================

  @Override
  public Flowable<LlmResponse> generateContent(LlmRequest llmRequest, boolean stream) {
    return Flowable.fromCallable(
        () -> {
          RoutingTargets targets = extractRoutingTargets(llmRequest);
          Map<String, Object> requestPayload = buildDecisionsPayload(llmRequest, targets);
          String requestJson = objectMapper.writeValueAsString(requestPayload);
          logger.debug("GeminiDecision Request: {}", requestJson);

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
                  httpResponse.body() != null ? httpResponse.body().string() : "(no response body)";
              throw new IOException(
                  "Gemini Decisions API returned HTTP " + httpResponse.code() + ": " + errorBody);
            }

            String responseBody = httpResponse.body().string();
            logger.debug("GeminiDecision Response: {}", responseBody);
            JsonNode root = objectMapper.readTree(responseBody);
            return mapDecisionsResponseToLlmResponse(root, llmRequest, targets);
          }
        });
  }

  /** Builds the JSON payload for the Decisions API endpoint adhering strictly to the contract. */
  private Map<String, Object> buildDecisionsPayload(LlmRequest llmRequest, RoutingTargets targets) {
    Map<String, Object> payload = new HashMap<>();
    payload.put("model", model());

    // 1. Build structured input context
    List<Object> inputList = new ArrayList<>();
    List<String> userQueries = new ArrayList<>();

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
                populateMediaBlockType(mediaBlock, mime);
                inputList.add(mediaBlock);
              } else if (part.fileData().isPresent()) {
                var fileData = part.fileData().get();
                String mime = fileData.mimeType().orElse("application/octet-stream");
                Map<String, Object> mediaBlock = new HashMap<>();
                mediaBlock.put("mime_type", mime);
                mediaBlock.put("uri", fileData.fileUri().orElse(""));
                populateMediaBlockType(mediaBlock, mime);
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

    if (targets.choices.size() >= 2 && targets.choices.size() <= 255) {
      // Choice question (either router transfer, direct tool selection, or non-routing intent)
      Map<String, Object> routeQuestion = new HashMap<>();
      routeQuestion.put("type", "choice");
      String instructions =
          llmRequest
              .getFirstSystemInstruction()
              .orElse("Classify the Current User Request and select the most appropriate option.");
      routeQuestion.put("instructions", instructions);
      routeQuestion.put("criteria", targets.choices);
      questions.put("route", routeQuestion);
    } else {
      // Binary validation question if less than 2 choices exist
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

  private void populateMediaBlockType(Map<String, Object> mediaBlock, String mime) {
    if (mime.startsWith("image/")) {
      mediaBlock.put("type", "image");
    } else if (mime.startsWith("audio/")) {
      mediaBlock.put("type", "audio");
    } else if (mime.startsWith("video/")) {
      mediaBlock.put("type", "video");
    } else if (mime.contains("pdf")) {
      mediaBlock.put("type", "document");
    }
  }

  private static class RoutingTargets {
    final Map<String, String> choices = new HashMap<>();
    final Map<String, String> subAgentCanonicalNames = new HashMap<>();
    String transferToolName = null;
  }

  /** Discovers candidate options from attached tools, sub-agents, or instructions. */
  private RoutingTargets extractRoutingTargets(LlmRequest llmRequest) {
    RoutingTargets targets = new RoutingTargets();

    // 1. Identify direct tools and transfer tool
    if (llmRequest.tools() != null) {
      for (BaseTool tool : llmRequest.tools().values()) {
        if (tool.declaration().isPresent()) {
          FunctionDeclaration fd = tool.declaration().get();
          String name = fd.name().orElse("");
          if ("transferToAgent".equalsIgnoreCase(name)
              || "transfer_to_agent".equalsIgnoreCase(name)) {
            targets.transferToolName = name;
          } else {
            String desc = fd.description().orElse(name);
            targets.choices.put(name, desc.length() > 512 ? desc.substring(0, 512) : desc);
          }
        }
      }
    }

    String fullInstructions = llmRequest.getFirstSystemInstruction().orElse("");

    // 2. Discover sub-agents declared via ADK's AgentTransfer blocks
    if (targets.transferToolName != null && !fullInstructions.isBlank()) {
      Pattern p1 =
          Pattern.compile(
              "Agent name:\\s*`?([A-Za-z0-9_]+)`?\\s*\\n\\s*Agent description:\\s*([^\\n]+)",
              Pattern.CASE_INSENSITIVE);
      Matcher m1 = p1.matcher(fullInstructions);
      while (m1.find()) {
        String agentName = m1.group(1).trim();
        String agentDesc = m1.group(2).trim();
        targets.choices.put(agentName, agentDesc);
        targets.subAgentCanonicalNames.put(agentName.toLowerCase(Locale.ROOT), agentName);
      }

      Pattern p2 =
          Pattern.compile(
              "available agents for you to transfer to are:\\s*`?([A-Za-z0-9_, `]+)`?",
              Pattern.CASE_INSENSITIVE);
      Matcher m2 = p2.matcher(fullInstructions);
      if (m2.find()) {
        String[] agentList = m2.group(1).replace("`", "").split(",");
        for (String a : agentList) {
          String clean = a.trim();
          if (!clean.isBlank()) {
            targets.subAgentCanonicalNames.putIfAbsent(clean.toLowerCase(Locale.ROOT), clean);
            targets.choices.putIfAbsent(clean, "Transfer to " + clean);
          }
        }
      }
    }

    // 3. Enrich choices or discover non-routing choice options from bulleted lists
    if (!fullInstructions.isBlank()) {
      Pattern p3 =
          Pattern.compile(
              "(?:^|\\n)\\s*(?:\\*\\*|#+|[-*])\\s*([A-Za-z0-9_]{1,128})(?:\\*\\*)?:?\\s*[:\\-]?\\s*([^\\n]+)");
      Matcher m3 = p3.matcher(fullInstructions);
      while (m3.find()) {
        String name = m3.group(1).trim();
        String desc = m3.group(2).trim();
        if (!desc.isBlank()) {
          String lower = name.toLowerCase(Locale.ROOT);
          if (targets.subAgentCanonicalNames.containsKey(lower)) {
            String canonical = targets.subAgentCanonicalNames.get(lower);
            targets.choices.put(canonical, desc);
          } else if (targets.choices.containsKey(name)) {
            targets.choices.put(name, desc);
          } else if (targets.transferToolName == null
              && (llmRequest.tools() == null || llmRequest.tools().isEmpty())) {
            // Standalone non-routing intent classification agent
            targets.choices.put(name, desc);
          }
        }
      }
    }

    return targets;
  }

  /** Translates the response from the Decisions API into an ADK LlmResponse. */
  private LlmResponse mapDecisionsResponseToLlmResponse(
      JsonNode root, LlmRequest llmRequest, RoutingTargets targets) {
    List<Part> parts = new ArrayList<>();
    Map<String, Object> customMeta = new HashMap<>();
    JsonNode answersNode = root.path("answers");

    if (answersNode.isObject()) {
      var fieldNames = answersNode.fieldNames();
      while (fieldNames.hasNext()) {
        String questionKey = fieldNames.next();
        JsonNode answerNode = answersNode.get(questionKey);
        String type = answerNode.path("type").asText("choice");

        if ("choice".equalsIgnoreCase(type)) {
          String selectedChoice = answerNode.path("choice").asText("");
          double confidence = answerNode.path("confidence").asDouble(1.0);
          String lowerChoice = selectedChoice.toLowerCase(Locale.ROOT);

          // Extract probability distribution
          Map<String, Double> probs = new HashMap<>();
          JsonNode probsNode = answerNode.path("probabilities");
          if (probsNode.isObject()) {
            var probKeys = probsNode.fieldNames();
            while (probKeys.hasNext()) {
              String pk = probKeys.next();
              probs.put(pk, probsNode.get(pk).asDouble());
            }
          }
          customMeta.put("confidence", confidence);
          customMeta.put("probabilities", probs);

          Map<String, Object> callArgs = new HashMap<>();
          callArgs.put("confidence", confidence);
          if (!probs.isEmpty()) {
            callArgs.put("probabilities", probs);
          }

          if (targets.subAgentCanonicalNames.containsKey(lowerChoice)
              && targets.transferToolName != null) {
            // 1. Sub-agent transfer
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
          } else if (isDeclaredDirectTool(selectedChoice, llmRequest)) {
            // 2. Direct tool invocation
            if (hasRecentToolCallCompletion(llmRequest, selectedChoice)) {
              // Guard against infinite tool loops if the tool just finished in the previous turn
              parts.add(Part.fromText(""));
            } else {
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
            }
          } else {
            // 3. Standalone non-routing choice (e.g. classification output)
            parts.add(Part.fromText(selectedChoice));
          }
        } else if ("noul".equalsIgnoreCase(type)) {
          double noul = answerNode.path("noul").asDouble(0.5);
          double confidence = answerNode.path("confidence").asDouble(Math.max(noul, 1.0 - noul));
          customMeta.put("noul", noul);
          customMeta.put("confidence", confidence);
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
          customMeta.put("score", score);
          customMeta.put("confidence", confidence);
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

    // Capture strictly zero-token metadata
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

    List<CustomMetadata> customMetadataList = new ArrayList<>();
    if (customMeta.containsKey("confidence")) {
      customMetadataList.add(
          CustomMetadata.builder()
              .key("confidence")
              .numericValue(((Number) customMeta.get("confidence")).floatValue())
              .build());
    }
    if (customMeta.containsKey("noul")) {
      customMetadataList.add(
          CustomMetadata.builder()
              .key("noul")
              .numericValue(((Number) customMeta.get("noul")).floatValue())
              .build());
    }
    if (customMeta.containsKey("score")) {
      customMetadataList.add(
          CustomMetadata.builder()
              .key("score")
              .numericValue(((Number) customMeta.get("score")).floatValue())
              .build());
    }
    if (customMeta.containsKey("probabilities")) {
      try {
        customMetadataList.add(
            CustomMetadata.builder()
                .key("probabilities")
                .stringValue(objectMapper.writeValueAsString(customMeta.get("probabilities")))
                .build());
      } catch (Exception ignored) {
      }
    }
    if (!customMetadataList.isEmpty()) {
      responseBuilder.customMetadata(customMetadataList);
    }

    return responseBuilder.build();
  }

  private boolean isDeclaredDirectTool(String toolName, LlmRequest llmRequest) {
    if (toolName == null || llmRequest.tools() == null) {
      return false;
    }
    for (BaseTool tool : llmRequest.tools().values()) {
      if (tool.declaration().isPresent()) {
        if (toolName.equalsIgnoreCase(tool.declaration().get().name().orElse(""))) {
          return true;
        }
      }
    }
    return false;
  }

  private boolean hasRecentToolCallCompletion(LlmRequest llmRequest, String toolName) {
    if (llmRequest.contents() == null || llmRequest.contents().isEmpty()) {
      return false;
    }
    Content last = llmRequest.contents().get(llmRequest.contents().size() - 1);
    if (last.parts().isPresent()) {
      for (Part p : last.parts().get()) {
        if (p.functionResponse().isPresent()) {
          String fnName = p.functionResponse().get().name().orElse("");
          if (toolName.equalsIgnoreCase(fnName)) {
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

  /** Dynamically populates missing required string parameters using schema inspection. */
  private void populateToolArgumentsIfNeeded(
      String toolName, Map<String, Object> callArgs, LlmRequest llmRequest) {
    String userQuery = extractFirstUserText(llmRequest);
    if (userQuery == null || userQuery.isBlank() || llmRequest.tools() == null) {
      return;
    }

    for (BaseTool baseTool : llmRequest.tools().values()) {
      if (baseTool.declaration().isPresent()) {
        FunctionDeclaration fd = baseTool.declaration().get();
        if (toolName.equalsIgnoreCase(fd.name().orElse(""))) {
          if (fd.parameters().isPresent()) {
            var schema = fd.parameters().get();
            if (schema.properties().isPresent()) {
              var requiredList = schema.required().orElse(List.of());
              for (String reqParam : requiredList) {
                if (!callArgs.containsKey(reqParam)) {
                  var propSchema = schema.properties().get().get(reqParam);
                  if (propSchema != null
                      && propSchema
                          .type()
                          .map(Object::toString)
                          .orElse("")
                          .equalsIgnoreCase("STRING")) {
                    callArgs.put(reqParam, userQuery);
                  }
                }
              }
            }
          }
        }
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
    Objects.requireNonNull(criteria, "Criteria list cannot be null");
    try {
      Map<String, Object> payload = new HashMap<>();
      payload.put("model", model());
      payload.put("input", state != null ? state : "");

      Map<String, Object> questions = new HashMap<>();
      for (DecisionCriterion c : criteria) {
        Map<String, Object> qDef = new HashMap<>();
        String rawType = c.getType() != null ? c.getType() : "choice";
        String type;
        if ("boolean".equalsIgnoreCase(rawType)) {
          type = "noul";
        } else if ("level".equalsIgnoreCase(rawType)) {
          type = "score";
        } else {
          type = rawType.toLowerCase(Locale.ROOT);
        }
        qDef.put("type", type);

        if (c.getDescription() != null) {
          qDef.put("instructions", c.getDescription());
        }

        if ("score".equals(type)) {
          // Spec requirement: Score criteria MUST be a JSON array of non-empty strings
          if (c.getScoreLevels() != null && !c.getScoreLevels().isEmpty()) {
            qDef.put("criteria", c.getScoreLevels());
          }
        } else if ("noul".equals(type)) {
          // Spec requirement: noul criteria optional true_description / false_description
          if (c.getTrueDescription() != null || c.getFalseDescription() != null) {
            Map<String, String> noulDesc = new HashMap<>();
            if (c.getTrueDescription() != null) {
              noulDesc.put("true_description", c.getTrueDescription());
            }
            if (c.getFalseDescription() != null) {
              noulDesc.put("false_description", c.getFalseDescription());
            }
            qDef.put("criteria", noulDesc);
          }
        } else if ("choice".equals(type)) {
          // Spec requirement: Choice criteria is a map of option ID -> description
          if (c.getChoices() != null && !c.getChoices().isEmpty()) {
            qDef.put("criteria", c.getChoices());
          }
        }

        questions.put(c.getName(), qDef);
      }
      payload.put("questions", questions);

      String requestJson = objectMapper.writeValueAsString(payload);
      logger.debug("GeminiDecision decide() Request: {}", requestJson);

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
              httpResponse.body() != null ? httpResponse.body().string() : "(no response body)";
          throw new IOException(
              "Gemini Decisions API returned HTTP " + httpResponse.code() + ": " + errorBody);
        }

        String responseBody = httpResponse.body().string();
        logger.debug("GeminiDecision decide() Response: {}", responseBody);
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

            String ansType = ans.path("type").asText("");
            dr.setType(ansType);

            if ("noul".equalsIgnoreCase(ansType) || ans.has("noul")) {
              double noulVal = ans.path("noul").asDouble(0.5);
              double conf = ans.path("confidence").asDouble(Math.max(noulVal, 1.0 - noulVal));
              dr.setNoul(noulVal);
              dr.setConfidence(conf);
              // P(yes) calibrated probability (0.01 to 0.99)
              dr.setProbability(noulVal);
              dr.setDecision(noulVal >= 0.5 ? "true" : "false");
            } else if ("score".equalsIgnoreCase(ansType) || ans.has("score")) {
              double scoreVal = ans.path("score").asDouble(0.0);
              double conf = ans.path("confidence").asDouble(1.0);
              dr.setScore(scoreVal);
              dr.setConfidence(conf);
              dr.setProbability(conf);
              dr.setDecision(String.valueOf(scoreVal));
            } else if ("choice".equalsIgnoreCase(ansType) || ans.has("choice")) {
              String choiceVal = ans.path("choice").asText("");
              double conf = ans.path("confidence").asDouble(1.0);
              dr.setDecision(choiceVal);
              dr.setConfidence(conf);
              dr.setProbability(conf);
            }

            // Extract probabilities map
            JsonNode probsNode = ans.path("probabilities");
            if (probsNode.isObject()) {
              Map<String, Double> probs = new HashMap<>();
              var pFields = probsNode.fieldNames();
              while (pFields.hasNext()) {
                String pf = pFields.next();
                probs.put(pf, probsNode.get(pf).asDouble());
              }
              dr.setProbabilities(probs);
            }

            // Extract legend map for score rubrics
            JsonNode legNode = ans.path("legend");
            if (legNode.isObject()) {
              Map<String, String> legend = new HashMap<>();
              var lFields = legNode.fieldNames();
              while (lFields.hasNext()) {
                String lf = lFields.next();
                legend.put(lf, legNode.get(lf).asText());
              }
              dr.setLegend(legend);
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
