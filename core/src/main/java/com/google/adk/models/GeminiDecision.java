package com.google.adk.models;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.models.decision.DecisionCriterion;
import com.google.adk.models.decision.DecisionResponse;
import com.google.adk.models.decision.DecisionResult;
import com.google.adk.models.decision.IDecisionModel;
import com.google.adk.tools.BaseTool;
import com.google.genai.types.Blob;
import com.google.genai.types.Content;
import com.google.genai.types.FileData;
import com.google.genai.types.FinishReason;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import com.google.genai.types.ModalityTokenCount;
import com.google.genai.types.Part;
import io.reactivex.rxjava3.core.Flowable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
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
 * <p>The Decisions API evaluates typed questions ({@code choice}, {@code noul}, {@code score})
 * over shared text, JSON, and multimodal inputs in a single forward pass, producing calibrated
 * probabilities with strictly 0 output tokens.
 */
public class GeminiDecision extends BaseLlm implements IDecisionModel {

  private static final Logger logger = LoggerFactory.getLogger(GeminiDecision.class);
  private static final MediaType JSON_MEDIA_TYPE =
      MediaType.parse("application/json; charset=utf-8");
  private static final ObjectMapper objectMapper = new ObjectMapper();

  public static final String DEFAULT_DECISION_ENDPOINT =
      "https://generativelanguage.googleapis.com/v1beta/decisions";
  public static final String DEFAULT_DECISION_MODEL = "gemini-decision-1";

  /** @deprecated Use {@link #DEFAULT_DECISION_ENDPOINT} instead. */
  @Deprecated public static final String DEFAULT_ENDPOINT = DEFAULT_DECISION_ENDPOINT;

  /** @deprecated Use {@link #DEFAULT_DECISION_MODEL} instead. */
  @Deprecated public static final String DEFAULT_MODEL = DEFAULT_DECISION_MODEL;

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
    this(DEFAULT_DECISION_MODEL, null, DEFAULT_DECISION_ENDPOINT, sharedHttpClient);
  }

  public GeminiDecision(String modelName) {
    this(modelName, null, DEFAULT_DECISION_ENDPOINT, sharedHttpClient);
  }

  public GeminiDecision(String modelName, String apiKey) {
    this(modelName, apiKey, DEFAULT_DECISION_ENDPOINT, sharedHttpClient);
  }

  public GeminiDecision(String modelName, String apiKey, String endpoint) {
    this(modelName, apiKey, endpoint, sharedHttpClient);
  }

  public GeminiDecision(
      String modelName, String apiKey, String endpoint, OkHttpClient httpClient) {
    super(modelName != null && !modelName.isBlank() ? modelName : DEFAULT_DECISION_MODEL);
    this.apiKey = apiKey;
    this.endpoint = endpoint != null && !endpoint.isBlank() ? endpoint : DEFAULT_DECISION_ENDPOINT;
    this.httpClient = httpClient != null ? httpClient : sharedHttpClient;
  }

  public static Builder builder() {
    return new Builder();
  }

  public static class Builder {
    private String modelName = DEFAULT_DECISION_MODEL;
    private String apiKey;
    private String endpoint = DEFAULT_DECISION_ENDPOINT;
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
    String envKey = System.getenv("GEMINI_DECISION_API_KEY");
    if (envKey != null && !envKey.isBlank()) {
      return envKey;
    }
    envKey = System.getenv("GOOGLE_DECISION_API_KEY");
    if (envKey != null && !envKey.isBlank()) {
      return envKey;
    }
    envKey = System.getenv("GOOGLE_API_KEY");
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
    String envEndpoint = System.getenv("GEMINI_DECISION_ENDPOINT");
    if (envEndpoint != null && !envEndpoint.isBlank()) {
      return envEndpoint;
    }
    envEndpoint = System.getenv("GOOGLE_DECISION_ENDPOINT");
    if (envEndpoint != null && !envEndpoint.isBlank()) {
      return envEndpoint;
    }
    envEndpoint = System.getenv("DECISION_API_ENDPOINT");
    if (envEndpoint != null && !envEndpoint.isBlank()) {
      return envEndpoint;
    }
    return DEFAULT_DECISION_ENDPOINT;
  }

  @Override
  public Flowable<LlmResponse> generateContent(LlmRequest llmRequest, boolean stream) {
    // Prevent infinite tool loops if a terminal direct tool response just completed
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

    // 2. Build questions map: extract custom multi-questions from instructions if defined
    Map<String, Object> questions = extractCustomQuestionsFromInstructions(llmRequest);

    // If "route" is not in custom questions and we have candidate choices, add "route"
    if (!questions.containsKey("route")) {
      if (targets.choices.size() >= 2) {
        Map<String, Object> routeQuestion = new HashMap<>();
        routeQuestion.put("type", "choice");
        String instructions =
            llmRequest
                .getFirstSystemInstruction()
                .orElse("Select the most appropriate agent or tool to handle this request.");
        routeQuestion.put("instructions", instructions);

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
      } else if (questions.isEmpty()) {
        // Default binary question if no questions defined at all
        Map<String, Object> defaultQuestion = new HashMap<>();
        defaultQuestion.put("type", "noul");
        String instructions =
            llmRequest.getFirstSystemInstruction().orElse("Does the user request require action?");
        defaultQuestion.put("instructions", instructions);
        questions.put("is_actionable", defaultQuestion);
      }
    }

    payload.put("questions", questions);
    return payload;
  }

  private Map<String, Object> extractCustomQuestionsFromInstructions(LlmRequest llmRequest) {
    Map<String, Object> customQuestions = new HashMap<>();
    StringBuilder sb = new StringBuilder();
    for (String si : llmRequest.getSystemInstructions()) {
      sb.append(si).append("\n");
    }
    String text = sb.toString();
    if (text.isBlank()) {
      return customQuestions;
    }

    // Matches embedded JSON questions block: ```questions ... ``` or ```json:questions ... ```
    Pattern p = Pattern.compile("```(?:json:)?questions\\s*\\n(.*?)\\n```", Pattern.DOTALL);
    Matcher m = p.matcher(text);
    if (m.find()) {
      try {
        JsonNode node = objectMapper.readTree(m.group(1).trim());
        if (node.isObject()) {
          var fields = node.fields();
          while (fields.hasNext()) {
            var entry = fields.next();
            String qKey = entry.getKey().trim();
            if (qKey.matches("[A-Za-z0-9_\\-]+") && qKey.length() <= 64) {
              Map<String, Object> qMap =
                  objectMapper.convertValue(
                      entry.getValue(), new TypeReference<Map<String, Object>>() {});
              customQuestions.put(qKey, qMap);
            }
          }
        }
      } catch (Exception e) {
        logger.debug("Could not parse embedded questions JSON block: {}", e.getMessage());
      }
    }

    return customQuestions;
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
      for (Map.Entry<String, BaseTool> entry : llmRequest.tools().entrySet()) {
        String name = entry.getKey();
        BaseTool bt = entry.getValue();
        String desc = bt.declaration().flatMap(FunctionDeclaration::description).orElse("");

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
    Map<String, Object> probabilitiesMap = new HashMap<>();
    Map<String, Object> allAnswersMap = new HashMap<>();

    if (answersNode.isObject()) {
      var it = answersNode.fields();
      while (it.hasNext()) {
        var entry = it.next();
        allAnswersMap.put(
            entry.getKey(),
            objectMapper.convertValue(
                entry.getValue(), new TypeReference<Map<String, Object>>() {}));
      }
    }

    if (answersNode.isObject() && answersNode.has("route")) {
      JsonNode routeAnswer = answersNode.path("route");
      String selectedChoice = routeAnswer.path("choice").asText();
      double confidence = routeAnswer.path("confidence").asDouble();
      topConfidence = confidence;

      Map<String, Object> callArgs = new HashMap<>();
      callArgs.put("confidence", confidence);

      if (routeAnswer.has("probabilities")) {
        JsonNode probs = routeAnswer.path("probabilities");
        probs
            .fields()
            .forEachRemaining(e -> probabilitiesMap.put(e.getKey(), e.getValue().asDouble()));
        callArgs.put("probabilities", probabilitiesMap);
      }

      // Preserve all evaluated decisions for downstream agent context
      if (allAnswersMap.size() > 1) {
        callArgs.put("decisions", allAnswersMap);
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

    // Non-routing use cases: emit decision results directly as content text
    if (!matchedTool) {
      if (answersNode.isObject() && answersNode.size() > 1) {
        try {
          parts.add(Part.fromText(objectMapper.writeValueAsString(allAnswersMap)));
        } catch (Exception e) {
          parts.add(Part.fromText(answersNode.toString()));
        }
      } else if (answersNode.has("route") && answersNode.path("route").has("choice")) {
        parts.add(Part.fromText(answersNode.path("route").path("choice").asText()));
      } else if (answersNode.has("is_actionable")) {
        JsonNode ans = answersNode.path("is_actionable");
        double noul = ans.path("noul").asDouble();
        parts.add(Part.fromText(noul >= 0.5 ? "true" : "false"));
        topConfidence = ans.path("confidence").asDouble();
      } else if (answersNode.isObject() && answersNode.size() == 1) {
        var singleAns = answersNode.elements().next();
        if (singleAns.has("choice")) {
          parts.add(Part.fromText(singleAns.path("choice").asText()));
        } else if (singleAns.has("noul")) {
          parts.add(Part.fromText(singleAns.path("noul").asDouble() >= 0.5 ? "true" : "false"));
        } else if (singleAns.has("score")) {
          parts.add(Part.fromText(String.valueOf(singleAns.path("score").asDouble())));
        } else {
          parts.add(Part.fromText(answersNode.toString()));
        }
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

    if (!allAnswersMap.isEmpty()) {
      List<com.google.genai.types.CustomMetadata> metaList = new ArrayList<>();
      for (Map.Entry<String, Object> entry : allAnswersMap.entrySet()) {
        try {
          metaList.add(
              com.google.genai.types.CustomMetadata.builder()
                  .key(entry.getKey())
                  .stringValue(objectMapper.writeValueAsString(entry.getValue()))
                  .build());
        } catch (Exception e) {
          metaList.add(
              com.google.genai.types.CustomMetadata.builder()
                  .key(entry.getKey())
                  .stringValue(String.valueOf(entry.getValue()))
                  .build());
        }
      }
      responseBuilder.customMetadata(metaList);
    }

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

  private void populateGenericToolArguments(
      String toolName, Map<String, Object> callArgs, LlmRequest llmRequest) {
    String userQuery = extractFirstUserText(llmRequest);
    if (userQuery.isBlank()) {
      return;
    }

    if (llmRequest.tools() != null && llmRequest.tools().containsKey(toolName)) {
      BaseTool bt = llmRequest.tools().get(toolName);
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
    return decideWithUsage(state, criteria).getResults();
  }

  @Override
  public List<DecisionResult> decide(List<Content> contents, List<DecisionCriterion> criteria) {
    return decideWithUsage(contents, criteria).getResults();
  }

  @Override
  public DecisionResponse decideWithUsage(String state, List<DecisionCriterion> criteria) {
    List<Content> contents = Collections.emptyList();
    if (state != null && !state.isBlank()) {
      contents = List.of(Content.builder().role("user").parts(Part.fromText(state)).build());
    }
    return decideWithUsage(contents, criteria);
  }

  @Override
  public DecisionResponse decideWithUsage(
      List<Content> contents, List<DecisionCriterion> criteria) {
    try {
      Map<String, Object> payload = new HashMap<>();
      payload.put("model", model());

      // Map contents to input
      List<Object> inputList = new ArrayList<>();
      if (contents != null) {
        for (Content c : contents) {
          if (c.parts().isPresent()) {
            for (Part p : c.parts().get()) {
              if (p.text().isPresent() && !p.text().get().isBlank()) {
                inputList.add(Map.of("type", "text", "text", p.text().get()));
              } else if (p.inlineData().isPresent()) {
                Blob b = p.inlineData().get();
                String mime = b.mimeType().orElse("image/jpeg");
                String b64 = b.data().map(bytes -> Base64.getEncoder().encodeToString(bytes)).orElse("");
                inputList.add(Map.of("type", resolveMediaBlockType(mime), "mime_type", mime, "data", b64));
              } else if (p.fileData().isPresent()) {
                FileData fd = p.fileData().get();
                String mime = fd.mimeType().orElse("application/pdf");
                inputList.add(Map.of("type", resolveMediaBlockType(mime), "mime_type", mime, "uri", fd.fileUri().orElse("")));
              }
            }
          }
        }
      }
      if (inputList.isEmpty()) {
        inputList.add(Map.of("type", "text", "text", ""));
      }
      payload.put("input", inputList);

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

        if ("score".equals(type)) {
          if (c.getScoreLevels() != null && !c.getScoreLevels().isEmpty()) {
            qDef.put("criteria", c.getScoreLevels());
          }
        } else if ("noul".equals(type)) {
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

        GenerateContentResponseUsageMetadata usageMetadata = null;
        JsonNode usageNode = root.path("usage");
        if (usageNode.isObject()) {
          int inTok = usageNode.path("total_input_tokens").asInt(0);
          int outTok = usageNode.path("total_output_tokens").asInt(0);
          usageMetadata =
              GenerateContentResponseUsageMetadata.builder()
                  .promptTokenCount(inTok)
                  .candidatesTokenCount(outTok)
                  .totalTokenCount(inTok + outTok)
                  .build();
        }

        return new DecisionResponse(results, usageMetadata);
      }
    } catch (Exception e) {
      throw new RuntimeException("Failed to execute Gemini Decisions API", e);
    }
  }
}
