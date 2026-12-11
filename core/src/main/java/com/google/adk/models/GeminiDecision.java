package com.google.adk.models;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.models.decision.DecisionCriterion;
import com.google.adk.models.decision.DecisionResult;
import com.google.adk.models.decision.IDecisionModel;
import com.google.genai.types.Blob;
import com.google.genai.types.Content;
import com.google.genai.types.FileData;
import com.google.genai.types.FinishReason;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import com.google.genai.types.ModalityTokenCount;
import com.google.genai.types.Part;
import com.google.genai.types.Tool;
import io.reactivex.rxjava3.core.Flowable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
 * Native implementation of the Google Gemini Decisions API ({@code gemini-decision-1}) extending
 * {@link BaseLlm} and implementing {@link IDecisionModel}.
 *
 * <p>The Decisions API evaluates typed questions ({@code choice}, {@code noul}, {@code score}) over
 * shared text, JSON, and multimodal inputs in a single forward pass, producing calibrated
 * probabilities with strictly 0 output tokens.
 */
public class GeminiDecision extends BaseLlm implements IDecisionModel {

  private static final Logger logger = LoggerFactory.getLogger(GeminiDecision.class);
  private static final MediaType JSON_MEDIA_TYPE =
      MediaType.parse("application/json; charset=utf-8");
  private static final ObjectMapper objectMapper = new ObjectMapper();

  public static final String DEFAULT_ENDPOINT =
      "https://generativelanguage.googleapis.com/v1beta/decisions";
  public static final String DEFAULT_MODEL = "gemini-decision-1";

  // Shared connection pool across all GeminiDecision instances
  private static final OkHttpClient sharedHttpClient =
      new OkHttpClient.Builder()
          .connectionPool(new ConnectionPool(32, 5, TimeUnit.MINUTES))
          .connectTimeout(15, TimeUnit.SECONDS)
          .readTimeout(20, TimeUnit.SECONDS)
          .build();

  private final String apiKey;
  private final String endpoint;
  private final OkHttpClient httpClient;

  public GeminiDecision() {
    this(DEFAULT_MODEL, null, DEFAULT_ENDPOINT, sharedHttpClient);
  }

  public GeminiDecision(String modelName) {
    this(modelName, null, DEFAULT_ENDPOINT, sharedHttpClient);
  }

  public GeminiDecision(String modelName, String apiKey) {
    this(modelName, apiKey, DEFAULT_ENDPOINT, sharedHttpClient);
  }

  public GeminiDecision(String modelName, String apiKey, String endpoint) {
    this(modelName, apiKey, endpoint, sharedHttpClient);
  }

  public GeminiDecision(String modelName, String apiKey, String endpoint, OkHttpClient httpClient) {
    super(modelName != null && !modelName.isBlank() ? modelName : DEFAULT_MODEL);
    this.apiKey = apiKey;
    this.endpoint = endpoint != null && !endpoint.isBlank() ? endpoint : DEFAULT_ENDPOINT;
    this.httpClient = httpClient != null ? httpClient : sharedHttpClient;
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
    if (this.apiKey != null && !this.apiKey.isBlank()) {
      return this.apiKey;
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
    if (this.endpoint != null && !this.endpoint.isBlank()) {
      return this.endpoint;
    }
    return DEFAULT_ENDPOINT;
  }

  @Override
  public Flowable<LlmResponse> generateContent(LlmRequest llmRequest, boolean stream) {
    // If a tool execution just completed in previous step and returned a terminal result,
    // emit empty response to prevent infinite loops.
    if (hasRecentCompletedToolResponse(llmRequest)) {
      logger.debug("Tool completed in previous step; emitting terminal response to stop turn.");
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
          RoutingTargets targets = extractRoutingTargets(llmRequest);
          Map<String, Object> requestPayload = buildDecisionsPayload(llmRequest, targets);
          String requestJson = objectMapper.writeValueAsString(requestPayload);
          logger.debug("GeminiDecision Request payload: {}", requestJson);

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
                  httpResponse.body() != null ? httpResponse.body().string() : "(empty response)";
              throw new IOException(
                  "Gemini Decisions API returned error " + httpResponse.code() + ": " + errorBody);
            }

            String responseBody = httpResponse.body().string();
            logger.debug("GeminiDecision Response: {}", responseBody);
            JsonNode root = objectMapper.readTree(responseBody);
            return mapDecisionsResponseToLlmResponse(root, llmRequest, targets);
          }
        });
  }

  /** Builds the official {@code /v1beta/decisions} payload from an {@link LlmRequest}. */
  private Map<String, Object> buildDecisionsPayload(LlmRequest llmRequest, RoutingTargets targets) {
    Map<String, Object> payload = new HashMap<>();
    payload.put("model", model());

    // 1. Build input context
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
                Blob blob = part.inlineData().get();
                Map<String, Object> mediaBlock = new HashMap<>();
                String mime = blob.mimeType().orElse("image/jpeg");
                mediaBlock.put("mime_type", mime);
                String base64Data =
                    blob.data().map(bytes -> Base64.getEncoder().encodeToString(bytes)).orElse("");
                mediaBlock.put("data", base64Data);
                mediaBlock.put("type", resolveMediaBlockType(mime));
                inputList.add(mediaBlock);
              } else if (part.fileData().isPresent()) {
                FileData fileData = part.fileData().get();
                Map<String, Object> fileBlock = new HashMap<>();
                String mime = fileData.mimeType().orElse("application/pdf");
                fileBlock.put("mime_type", mime);
                fileBlock.put("uri", fileData.fileUri().orElse(""));
                fileBlock.put("type", resolveMediaBlockType(mime));
                inputList.add(fileBlock);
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
    if (targets.choices.size() >= 2) {
      Map<String, Object> routeQuestion = new HashMap<>();
      routeQuestion.put("type", "choice");
      String instructions =
          llmRequest
              .getFirstSystemInstruction()
              .orElse("Select the most appropriate agent or tool to handle this request.");
      routeQuestion.put("instructions", instructions);

      // Validate & cap options to max 255 and option key <= 128 chars
      Map<String, String> criteriaMap = new HashMap<>();
      int count = 0;
      for (Map.Entry<String, String> entry : targets.choices.entrySet()) {
        if (count >= 255) {
          break;
        }
        String optKey = entry.getKey();
        if (optKey.length() > 128) {
          optKey = optKey.substring(0, 128);
        }
        criteriaMap.put(optKey, entry.getValue());
        count++;
      }
      routeQuestion.put("criteria", criteriaMap);
      questions.put("route", routeQuestion);
    } else {
      // Binary check if fewer than 2 choices exist
      Map<String, Object> defaultQuestion = new HashMap<>();
      defaultQuestion.put("type", "noul");
      String instructions =
          llmRequest.getFirstSystemInstruction().orElse("Does the user request require action?");
      defaultQuestion.put("instructions", instructions);
      questions.put("is_actionable", defaultQuestion);
    }

    payload.put("questions", questions);
    return payload;
  }

  private String resolveMediaBlockType(String mime) {
    if (mime.startsWith("image/")) {
      return "image";
    } else if (mime.startsWith("audio/")) {
      return "audio";
    } else if (mime.startsWith("video/")) {
      return "video";
    } else if (mime.contains("pdf")) {
      return "document";
    }
    return "document";
  }

  private static class RoutingTargets {
    final Map<String, String> choices = new HashMap<>();
    final Map<String, String> subAgentCanonicalNames = new HashMap<>();
    String transferToolName = null;
  }

  /** Identifies candidate routing targets by inspecting request tools and system instructions. */
  private RoutingTargets extractRoutingTargets(LlmRequest llmRequest) {
    RoutingTargets targets = new RoutingTargets();

    // 1. Inspect registered tools (Map<String, BaseTool>)
    if (llmRequest.tools() != null) {
      for (Map.Entry<String, com.google.adk.tools.BaseTool> entry :
          llmRequest.tools().entrySet()) {
        String name = entry.getKey();
        com.google.adk.tools.BaseTool bt = entry.getValue();
        String desc =
            bt.declaration()
                .flatMap(FunctionDeclaration::description)
                .orElse("");

        if ("transferToAgent".equalsIgnoreCase(name)
            || "transfer_to_agent".equalsIgnoreCase(name)) {
          targets.transferToolName = name;
        } else if (!name.isBlank()) {
          targets.choices.put(name, desc);
        }
      }
    }

    // 2. Extract sub-agents injected by ADK AgentTransfer
    StringBuilder sb = new StringBuilder();
    for (String si : llmRequest.getSystemInstructions()) {
      sb.append(si).append("\n");
    }
    String fullInstructions = sb.toString();

    if (!fullInstructions.isBlank()) {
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
              "available agents for you to transfer to are\\s*([^\\.]+)\\.",
              Pattern.CASE_INSENSITIVE);
      Matcher m2 = p2.matcher(fullInstructions);
      if (m2.find()) {
        String[] agents = m2.group(1).split(",|and");
        for (String a : agents) {
          String clean = a.replace("[", "").replace("]", "").replace("`", "").trim();
          if (!clean.isBlank()) {
            targets.subAgentCanonicalNames.put(clean.toLowerCase(Locale.ROOT), clean);
            if (!targets.choices.containsKey(clean)) {
              targets.choices.put(clean, "");
            }
          }
        }
      }
    }

    // 3. Enrich registered choices with custom markdown criteria (- OptionName: Description)
    if (!fullInstructions.isBlank()) {
      Pattern p3 =
          Pattern.compile(
              "(?:^|\\n)\\s*(?:\\*\\*|#+|[-*])\\s*([A-Za-z0-9_]+)(?:\\*\\*)?:?\\s*[:\\-]?\\s*([^\\n]+)");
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
          }
        }
      }
    }

    return targets;
  }

  /** Translates the Decisions API response into an {@link LlmResponse}. */
  private LlmResponse mapDecisionsResponseToLlmResponse(
      JsonNode root, LlmRequest llmRequest, RoutingTargets targets) {
    List<Part> parts = new ArrayList<>();
    JsonNode answersNode = root.path("answers");

    boolean matchedTool = false;
    double topConfidence = 0.0;
    String topOutcome = "";
    Map<String, Object> probabilitiesMap = new HashMap<>();

    if (answersNode.isObject() && answersNode.has("route")) {
      JsonNode routeAnswer = answersNode.path("route");
      String selectedChoice = routeAnswer.path("choice").asText();
      double confidence = routeAnswer.path("confidence").asDouble();
      topConfidence = confidence;
      topOutcome = selectedChoice;

      Map<String, Object> callArgs = new HashMap<>();
      callArgs.put("confidence", confidence);

      if (routeAnswer.has("probabilities")) {
        JsonNode probs = routeAnswer.path("probabilities");
        probs
            .fields()
            .forEachRemaining(e -> probabilitiesMap.put(e.getKey(), e.getValue().asDouble()));
        callArgs.put("probabilities", probabilitiesMap);
      }

      if (!selectedChoice.isBlank()) {
        String lowerChoice = selectedChoice.toLowerCase(Locale.ROOT);
        if (targets.subAgentCanonicalNames.containsKey(lowerChoice)
            && targets.transferToolName != null) {
          // Sub-agent: emit transferToAgent with mandatory agent_name
          String canonicalAgentName = targets.subAgentCanonicalNames.get(lowerChoice);
          callArgs.put("agent_name", canonicalAgentName);

          parts.add(
              Part.builder()
                  .functionCall(
                      FunctionCall.builder()
                          .id(generateFunctionCallId())
                          .name(targets.transferToolName)
                          .args(callArgs)
                          .build())
                  .build());
          matchedTool = true;
        } else if (targets.choices.containsKey(selectedChoice)) {
          // Direct tool: populate parameter args generically
          populateGenericToolArguments(selectedChoice, callArgs, llmRequest);

          parts.add(
              Part.builder()
                  .functionCall(
                      FunctionCall.builder()
                          .id(generateFunctionCallId())
                          .name(selectedChoice)
                          .args(callArgs)
                          .build())
                  .build());
          matchedTool = true;
        }
      }
    }

    // Non-routing use case: If no subagents or tools matched, return decision as text content
    if (!matchedTool) {
      if (answersNode.has("route") && answersNode.path("route").has("choice")) {
        parts.add(Part.fromText(answersNode.path("route").path("choice").asText()));
      } else if (answersNode.has("is_actionable")) {
        JsonNode ans = answersNode.path("is_actionable");
        double noul = ans.path("noul").asDouble();
        parts.add(Part.fromText(noul >= 0.5 ? "true" : "false"));
        topConfidence = ans.path("confidence").asDouble();
        topOutcome = String.valueOf(noul);
      } else {
        parts.add(Part.fromText(answersNode.toString()));
      }
    }

    LlmResponse.Builder responseBuilder =
        LlmResponse.builder()
            .content(Content.builder().role("model").parts(parts).build())
            .partial(false)
            .turnComplete(true)
            .modelVersion(model())
            .finishReason(new FinishReason(FinishReason.Known.STOP));

    // Map token usage metadata (strictly 0 output tokens)
    JsonNode usageNode = root.path("usage");
    if (usageNode.isObject()) {
      int inputTokens = usageNode.path("total_input_tokens").asInt();
      int outputTokens = usageNode.path("total_output_tokens").asInt(0);

      List<ModalityTokenCount> modalityDetails = new ArrayList<>();
      JsonNode modalityArray = usageNode.path("input_tokens_by_modality");
      if (modalityArray.isArray()) {
        for (JsonNode mNode : modalityArray) {
          String modality = mNode.path("modality").asText("text");
          int count = mNode.path("tokens").asInt(0);
          modalityDetails.add(
              ModalityTokenCount.builder().modality(modality).tokenCount(count).build());
        }
      }

      responseBuilder.usageMetadata(
          GenerateContentResponseUsageMetadata.builder()
              .promptTokenCount(inputTokens)
              .candidatesTokenCount(outputTokens)
              .totalTokenCount(inputTokens + outputTokens)
              .promptTokensDetails(modalityDetails)
              .build());
    }

    return responseBuilder.build();
  }

  private String generateFunctionCallId() {
    return "adk-" + java.util.UUID.randomUUID().toString();
  }

  private boolean hasRecentCompletedToolResponse(LlmRequest llmRequest) {
    if (llmRequest.contents() == null || llmRequest.contents().isEmpty()) {
      return false;
    }
    Content last = llmRequest.contents().get(llmRequest.contents().size() - 1);
    if (last.parts().isPresent()) {
      for (Part p : last.parts().get()) {
        if (p.functionResponse().isPresent()) {
          // A tool response just completed; check if it was a non-transfer tool
          String fnName = p.functionResponse().get().name().orElse("");
          if (!"transferToAgent".equalsIgnoreCase(fnName)
              && !"transfer_to_agent".equalsIgnoreCase(fnName)) {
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
            if (p.functionResponse().isEmpty() && p.text().isPresent()) {
              String t = p.text().get().trim();
              if (!t.isBlank()) {
                return t;
              }
            }
          }
        }
      }
    }
    return "";
  }

  /**
   * Generically populates tool arguments from the user query without domain-specific hardcoding.
   */
  private void populateGenericToolArguments(
      String toolName, Map<String, Object> callArgs, LlmRequest llmRequest) {
    String userQuery = extractFirstUserText(llmRequest);
    if (userQuery.isBlank()) {
      return;
    }

    if (llmRequest.tools() != null && llmRequest.tools().containsKey(toolName)) {
      com.google.adk.tools.BaseTool bt = llmRequest.tools().get(toolName);
      if (bt != null && bt.declaration().isPresent()) {
        FunctionDeclaration fd = bt.declaration().get();
        if (fd.parameters().isPresent()) {
          var schema = fd.parameters().get();
          if (schema.properties().isPresent()) {
            for (String paramName : schema.properties().get().keySet()) {
              String lower = paramName.toLowerCase(Locale.ROOT);
              if (lower.contains("query")
                  || lower.contains("text")
                  || lower.contains("token")
                  || lower.contains("input")) {
                if (!callArgs.containsKey(paramName)) {
                  callArgs.put(paramName, userQuery);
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
    try {
      Map<String, Object> payload = new HashMap<>();
      payload.put("model", model());
      payload.put("input", state != null ? state : "");

      Map<String, Object> questions = new HashMap<>();
      for (DecisionCriterion c : criteria) {
        Map<String, Object> qDef = new HashMap<>();
        String type = c.getType() != null ? c.getType().toLowerCase(Locale.ROOT) : "choice";
        if ("boolean".equals(type)) {
          type = "noul";
        } else if ("level".equals(type)) {
          type = "score";
        }
        qDef.put("type", type);

        if (c.getInstructions() != null) {
          qDef.put("instructions", c.getInstructions());
        }

        // Correct criteria formatting per question type
        if ("score".equals(type)) {
          // Spec requirement: JSON array of non-empty strings ordered lowest to highest
          if (c.getScoreLevels() != null && !c.getScoreLevels().isEmpty()) {
            qDef.put("criteria", c.getScoreLevels());
          }
        } else if ("noul".equals(type)) {
          // Spec requirement: optional true_description and false_description map
          Map<String, String> noulCriteria = new HashMap<>();
          if (c.getTrueDescription() != null) {
            noulCriteria.put("true_description", c.getTrueDescription());
          }
          if (c.getFalseDescription() != null) {
            noulCriteria.put("false_description", c.getFalseDescription());
          }
          if (!noulCriteria.isEmpty()) {
            qDef.put("criteria", noulCriteria);
          }
        } else {
          // 'choice': Map of option_id -> description
          if (c.getChoices() != null && !c.getChoices().isEmpty()) {
            qDef.put("criteria", c.getChoices());
          }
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
            String ansType = ans.path("type").asText("choice");
            dr.setType(ansType);

            if (ans.has("choice")) {
              dr.setDecision(ans.get("choice").asText());
            } else if (ans.has("noul")) {
              double nVal = ans.get("noul").asDouble();
              dr.setNoul(nVal);
              dr.setDecision(nVal >= 0.5 ? "true" : "false");
            } else if (ans.has("score")) {
              double sVal = ans.get("score").asDouble();
              dr.setScore(sVal);
              dr.setDecision(String.valueOf(sVal));
            }

            if (ans.has("confidence")) {
              dr.setConfidence(ans.get("confidence").asDouble());
            } else if (dr.getNoul() != null) {
              dr.setConfidence(Math.max(dr.getNoul(), 1.0 - dr.getNoul()));
            }

            if (ans.has("probabilities") && ans.get("probabilities").isObject()) {
              Map<String, Double> probs =
                  objectMapper.convertValue(
                      ans.get("probabilities"), new TypeReference<Map<String, Double>>() {});
              dr.setProbabilities(probs);
            }

            if (ans.has("legend") && ans.get("legend").isObject()) {
              Map<String, String> legend =
                  objectMapper.convertValue(
                      ans.get("legend"), new TypeReference<Map<String, String>>() {});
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
