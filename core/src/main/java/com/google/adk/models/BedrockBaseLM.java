/*
 * Click nbfs://nbhost/SystemFileSystem/Templates/Licenses/license-default.txt to change this license
 * Click nbfs://nbhost/SystemFileSystem/Templates/Classes/Class.java to edit this template
 */
package com.google.adk.models;

import static com.google.adk.models.RedbusADG.cleanForIdentifierPattern;
import static com.google.common.collect.ImmutableList.toImmutableList;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import com.google.adk.models.errors.LlmHttpException;
import com.google.adk.tools.BaseTool;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.Iterables;
import com.google.genai.types.Blob;
import com.google.genai.types.Content;
import com.google.genai.types.CustomMetadata;
import com.google.genai.types.FileData;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.GenerateContentConfig;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import com.google.genai.types.MediaModality;
import com.google.genai.types.ModalityTokenCount;
import com.google.genai.types.Part;
import com.google.genai.types.Schema;
import io.reactivex.rxjava3.core.BackpressureStrategy;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.schedulers.Schedulers;
import java.io.BufferedReader;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.net.ProtocolException;
import java.net.URI;
import java.net.URL;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.logging.Level;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.json.JSONArray;
import org.json.JSONObject;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.token.credentials.StaticTokenProvider;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.document.Document;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.regions.providers.DefaultAwsRegionProviderChain;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeAsyncClient;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeAsyncClientBuilder;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient;
import software.amazon.awssdk.services.bedrockruntime.auth.scheme.BedrockRuntimeAuthSchemeProvider;
import software.amazon.awssdk.services.bedrockruntime.model.AudioBlock;
import software.amazon.awssdk.services.bedrockruntime.model.AudioSource;
import software.amazon.awssdk.services.bedrockruntime.model.BedrockRuntimeException;
import software.amazon.awssdk.services.bedrockruntime.model.ContentBlock;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseRequest;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseResponse;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseStreamOutput;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseStreamRequest;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseStreamResponseHandler;
import software.amazon.awssdk.services.bedrockruntime.model.DocumentBlock;
import software.amazon.awssdk.services.bedrockruntime.model.DocumentSource;
import software.amazon.awssdk.services.bedrockruntime.model.ImageBlock;
import software.amazon.awssdk.services.bedrockruntime.model.ImageSource;
import software.amazon.awssdk.services.bedrockruntime.model.Message;
import software.amazon.awssdk.services.bedrockruntime.model.ReasoningContentBlock;
import software.amazon.awssdk.services.bedrockruntime.model.ReasoningTextBlock;
import software.amazon.awssdk.services.bedrockruntime.model.S3Location;
import software.amazon.awssdk.services.bedrockruntime.model.SystemContentBlock;
import software.amazon.awssdk.services.bedrockruntime.model.Tool;
import software.amazon.awssdk.services.bedrockruntime.model.ToolConfiguration;
import software.amazon.awssdk.services.bedrockruntime.model.ToolInputSchema;
import software.amazon.awssdk.services.bedrockruntime.model.ToolResultBlock;
import software.amazon.awssdk.services.bedrockruntime.model.ToolResultContentBlock;
import software.amazon.awssdk.services.bedrockruntime.model.ToolSpecification;
import software.amazon.awssdk.services.bedrockruntime.model.ToolUseBlock;
import software.amazon.awssdk.services.bedrockruntime.model.VideoBlock;
import software.amazon.awssdk.services.bedrockruntime.model.VideoSource;

/**
 * @author ryzen
 * @author Manoj Kumar, Sandeep Belgavi
 * @date 2025-06-27
 */
public class BedrockBaseLM extends BaseLlm {

  public static final String BEDROCK_ENV_VAR = "BEDROCK_URL";
  private static final String BEDROCK_REASONING_CONTENT_METADATA = "bedrockReasoningContent";
  public String D_URL = null;

  /**
   * Bearer token env vars (checked in order). BEDROCK_API_KEY (FMIS) preferred - works for both
   * Converse + foundation-models in ap-south-1/ap-southeast-1. AWS_BEARER_TOKEN_BEDROCK is legacy.
   */
  private static final String[] BEARER_TOKEN_ENV_VARS = {
    "BEDROCK_API_KEY", // FMIS key - works for Converse + foundation-models
    "AWS_BEARER_TOKEN_BEDROCK", // Legacy runtime token
    "BEDROCK_BEARER_TOKEN",
    "BEDROCK_TOKEN"
  };

  /** Returns Bearer token from env. Prefers BEDROCK_API_KEY (FMIS) when available. */
  public static String getBearerToken() {
    return getBearerToken(System.getenv());
  }

  static String getBearerToken(Map<String, String> environment) {
    for (String name : BEARER_TOKEN_ENV_VARS) {
      String v = environment.get(name);
      if (v != null && !v.isBlank()) return v;
    }
    return null;
  }

  /** Base URL for Converse API. Uses BEDROCK_URL, or BEDROCK_REGION, or default ap-south-1. */
  private static String getBedrockBaseUrl(String overrideUrl) {
    if (overrideUrl != null && !overrideUrl.isBlank()) return overrideUrl;
    String url = System.getenv(BEDROCK_ENV_VAR);
    if (url != null && !url.isBlank()) return url;
    String region = System.getenv("BEDROCK_REGION");
    if (region == null || region.isBlank()) region = "ap-south-1";
    return "https://bedrock-runtime." + region + ".amazonaws.com";
  }

  static Region resolveBedrockRegion(Map<String, String> environment) {
    String configured = environment.get("BEDROCK_REGION");
    if (configured == null || configured.isBlank()) {
      configured = environment.get("AWS_REGION");
    }
    if (configured != null && !configured.isBlank()) {
      return Region.of(configured.trim());
    }
    try {
      return DefaultAwsRegionProviderChain.builder().build().getRegion();
    } catch (RuntimeException ignored) {
      return Region.AP_SOUTH_1;
    }
  }

  private Region resolveBedrockRegion() {
    return resolveBedrockRegion(System.getenv());
  }

  private URI resolveEndpointOverride() {
    String configured = D_URL;
    if (configured == null || configured.isBlank()) {
      configured = System.getenv(BEDROCK_ENV_VAR);
    }
    if (configured == null || configured.isBlank()) {
      return null;
    }
    String normalized = configured.trim().replaceAll("/+$", "").replaceAll("/model$", "");
    return URI.create(normalized);
  }

  BedrockRuntimeClient createBedrockRuntimeClient() {
    var builder =
        BedrockRuntimeClient.builder()
            .credentialsProvider(
                DefaultCredentialsProvider.builder().asyncCredentialUpdateEnabled(true).build())
            .region(resolveBedrockRegion());
    URI endpoint = resolveEndpointOverride();
    if (endpoint != null) {
      builder.endpointOverride(endpoint);
    }
    return builder.build();
  }

  // Shared across model/agent recreation. Model IDs are request fields, not client configuration.
  private record AsyncClientKey(Region region, URI endpoint, String authenticationFingerprint) {}

  static final class AsyncClients implements AutoCloseable {
    private final Map<AsyncClientKey, BedrockRuntimeAsyncClient> clients = new HashMap<>();
    private boolean closed;

    synchronized BedrockRuntimeAsyncClient get(
        Region region, URI endpoint, String token, Supplier<BedrockRuntimeAsyncClient> factory) {
      if (closed) throw new IllegalStateException("Bedrock clients have been shut down");
      String authentication =
          token == null || token.isBlank()
              ? "iam-default-chain"
              : "bearer:"
                  + com.google.common.hash.Hashing.sha256()
                      .hashString(token, java.nio.charset.StandardCharsets.UTF_8);
      return clients.computeIfAbsent(
          new AsyncClientKey(region, endpoint, authentication), ignored -> factory.get());
    }

    @Override
    public synchronized void close() {
      if (closed) return;
      closed = true;
      for (BedrockRuntimeAsyncClient client : clients.values()) {
        try {
          client.close();
        } catch (RuntimeException error) {
          logger.warn("Could not close shared Bedrock client during shutdown", error);
        }
      }
      clients.clear();
    }
  }

  private static final class SharedAsyncClients {
    static final AsyncClients INSTANCE = new AsyncClients();

    static {
      Runtime.getRuntime()
          .addShutdownHook(new Thread(INSTANCE::close, "adk-bedrock-client-shutdown"));
    }
  }

  BedrockRuntimeAsyncClient createBedrockRuntimeAsyncClient() {
    String token = getBearerToken();
    return SharedAsyncClients.INSTANCE.get(
        resolveBedrockRegion(),
        resolveEndpointOverride(),
        token,
        () -> createBedrockRuntimeAsyncClient(token));
  }

  BedrockRuntimeAsyncClient createBedrockRuntimeAsyncClient(String bearerToken) {
    return createBedrockRuntimeAsyncClient(bearerToken, BedrockRuntimeAsyncClient.builder());
  }

  // Allow a test HTTP transport while exercising the production authentication configuration.
  BedrockRuntimeAsyncClient createBedrockRuntimeAsyncClient(
      String bearerToken, BedrockRuntimeAsyncClientBuilder builder) {
    builder.region(resolveBedrockRegion());
    if (bearerToken != null && !bearerToken.isBlank()) {
      builder
          .tokenProvider(StaticTokenProvider.create(() -> bearerToken))
          .authSchemeProvider(
              BedrockRuntimeAuthSchemeProvider.defaultProvider(List.of("httpBearerAuth")));
    } else {
      builder.credentialsProvider(
          DefaultCredentialsProvider.builder().asyncCredentialUpdateEnabled(true).build());
    }
    URI endpoint = resolveEndpointOverride();
    if (endpoint != null) {
      builder.endpointOverride(endpoint);
    }
    return builder.build();
  }

  /**
   * Returns the full Converse API URL. Handles BEDROCK_URL with or without trailing /model to avoid
   * double /model/ in path.
   */
  private static String buildConverseUrl(String baseUrl, String model) {
    String base = baseUrl == null ? "" : baseUrl.trim().replaceAll("/+$", "");
    if (base.endsWith("/model")) {
      return base + "/" + model + "/converse";
    }
    return base + "/model/" + model + "/converse";
  }

  private static JSONArray buildSystemArray(String systemText) {
    JSONArray system = new JSONArray();
    if (systemText != null && !systemText.isEmpty()) {
      system.put(new JSONObject().put("text", systemText));
    }
    return system;
  }

  private static String mapBedrockRole(String adkRole) {
    if ("model".equals(adkRole) || "assistant".equals(adkRole)) {
      return "assistant";
    }
    return "user";
  }

  static final class ToolCallIds {
    private static final Pattern VALID_ID = Pattern.compile("[a-zA-Z0-9_.:-]{1,64}");
    private record PendingCall(String sourceId, String name, String bedrockId) {}
    private final Set<String> reservedIds = new HashSet<>();
    private final Set<String> seenSourceIds = new HashSet<>();
    private final List<PendingCall> pending = new ArrayList<>();
    private int nextGeneratedId;

    ToolCallIds(List<Content> contents) {
      for (Content content : contents) {
        for (Part part : content.parts().orElse(ImmutableList.of())) {
          part.functionCall().flatMap(FunctionCall::id)
              .filter(id -> VALID_ID.matcher(id).matches()).ifPresent(reservedIds::add);
        }
      }
    }

    String forCall(FunctionCall call) {
      String sourceId = call.id().filter(id -> !id.isBlank()).orElse(null);
      String name = call.name().filter(n -> !n.isBlank())
          .orElseThrow(() -> new IllegalArgumentException("Tool call name is missing"));
      if (sourceId != null && !seenSourceIds.add(sourceId)) {
        throw new IllegalArgumentException("Duplicate tool call ID in Bedrock history");
      }
      String bedrockId = sourceId != null && VALID_ID.matcher(sourceId).matches()
          ? sourceId : nextId();
      pending.add(new PendingCall(sourceId, name, bedrockId));
      return bedrockId;
    }

    String forResponse(FunctionResponse response) {
      String sourceId = response.id().filter(id -> !id.isBlank()).orElse(null);
      String name = response.name().filter(n -> !n.isBlank()).orElse(null);
      List<PendingCall> matches = pending.stream()
          .filter(call -> sourceId != null
              ? sourceId.equals(call.sourceId()) && (name == null || name.equals(call.name()))
              : name != null && name.equals(call.name()))
          .toList();
      if (matches.size() != 1) {
        throw new IllegalArgumentException(
            "Cannot uniquely match tool response to an unanswered call");
      }
      PendingCall matched = matches.get(0);
      pending.remove(matched);
      return matched.bedrockId();
    }

    private String nextId() {
      String candidate;
      do {
        candidate = "bedrock_tool_" + nextGeneratedId++;
      } while (!reservedIds.add(candidate));
      return candidate;
    }
  }

  /** Converts ADK Content to a Bedrock Converse message with proper toolUse/toolResult blocks. */
  static JSONObject contentToBedrockMessage(
      Content item, ToolCallIds toolCallIds) {
    JSONObject messageQuantum = new JSONObject();
    String bedrockRole = mapBedrockRole(item.role().orElse("user"));
    messageQuantum.put("role", bedrockRole);
    JSONArray contentArray = new JSONArray();

    for (Part part : item.parts().orElse(ImmutableList.of())) {
      Object bedrockReasoningContent =
          part.partMetadata()
              .map(metadata -> metadata.get(BEDROCK_REASONING_CONTENT_METADATA))
              .orElse(null);
      if ("assistant".equals(bedrockRole)
          && bedrockReasoningContent instanceof Map<?, ?> reasoningContent) {
        // Bedrock requires reasoning content (including signatures/redacted data) to be returned
        // unchanged on subsequent assistant turns. Bedrock rejects reasoning content in user and
        // tool-result messages, so the role check is mandatory even if ADK propagated metadata.
        contentArray.put(
            new JSONObject().put("reasoningContent", new JSONObject(reasoningContent)));
      } else if (part.functionResponse().isPresent()) {
        var fr = part.functionResponse().get();
        JSONObject toolResult = new JSONObject();
        toolResult.put("toolUseId", toolCallIds.forResponse(fr));
        toolResult.put("status", "success");
        JSONArray resultContent = new JSONArray();
        resultContent.put(
            new JSONObject().put("json", new JSONObject(fr.response().orElse(Map.of()))));
        toolResult.put("content", resultContent);
        contentArray.put(new JSONObject().put("toolResult", toolResult));
      } else if (part.functionCall().isPresent()) {
        var fc = part.functionCall().get();
        String name = fc.name().orElse("tool");
        JSONObject toolUse = new JSONObject();
        toolUse.put("toolUseId", toolCallIds.forCall(fc));
        toolUse.put("name", name);
        toolUse.put("input", new JSONObject(fc.args().orElse(Map.of())));
        contentArray.put(new JSONObject().put("toolUse", toolUse));
      } else if (part.inlineData().isPresent()) {
        if (!"user".equals(bedrockRole)) {
          throw new IllegalArgumentException(
              "Bedrock attachments are supported only in user messages");
        }
        contentArray.put(inlineDataToBedrockBlock(part.inlineData().get()));
      } else if (part.fileData().isPresent()) {
        if (!"user".equals(bedrockRole)) {
          throw new IllegalArgumentException("Bedrock attachments are supported only in user messages");
        }
        contentArray.put(fileDataToBedrockBlock(part.fileData().get()));
      } else if (part.text().isPresent() && !part.text().get().isBlank()) {
        contentArray.put(new JSONObject().put("text", part.text().get()));
      }
    }

    boolean hasDocument = false;
    boolean hasText = false;
    for (int i = 0; i < contentArray.length(); i++) {
      hasDocument |= contentArray.getJSONObject(i).has("document");
      hasText |= contentArray.getJSONObject(i).has("text");
    }
    if (hasDocument && !hasText) {
      contentArray.put(new JSONObject().put("text", "Please analyze the attached document."));
    }
    messageQuantum.put("content", contentArray);
    return messageQuantum;
  }

  private static JSONObject inlineDataToBedrockBlock(Blob blob) {
    byte[] bytes =
        blob.data()
            .filter(data -> data.length > 0)
            .orElseThrow(() -> new IllegalArgumentException("Attachment data is empty"));
    JSONObject source = new JSONObject().put("bytes", Base64.getEncoder().encodeToString(bytes));
    return mediaToBedrockBlock(blob.mimeType().orElse(""), source);
  }

  private static JSONObject fileDataToBedrockBlock(FileData file) {
    String value = file.fileUri().orElseThrow(
        () -> new IllegalArgumentException("Attachment URI is missing"));
    URI uri;
    try {
      uri = URI.create(value);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("Invalid Bedrock attachment URI");
    }
    if (!"s3".equals(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
        || uri.getPort() != -1 || uri.getRawQuery() != null || uri.getRawFragment() != null
        || uri.getRawPath() == null || uri.getRawPath().length() < 2) {
      throw new IllegalArgumentException("Bedrock file attachments require an s3://bucket/key URI");
    }
    JSONObject source = new JSONObject().put("s3Location", new JSONObject().put("uri", value));
    return mediaToBedrockBlock(file.mimeType().orElse(""), source);
  }

  private static JSONObject mediaToBedrockBlock(String rawMime, JSONObject source) {
    String mime = rawMime.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
    String kind;
    String format;
    switch (mime) {
      case "image/jpeg", "image/jpg" -> { kind = "image"; format = "jpeg"; }
      case "image/png", "image/gif", "image/webp" -> { kind = "image"; format = mime.substring(6); }
      case "application/pdf" -> { kind = "document"; format = "pdf"; }
      case "text/csv" -> { kind = "document"; format = "csv"; }
      case "application/msword" -> { kind = "document"; format = "doc"; }
      case "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> { kind = "document"; format = "docx"; }
      case "application/vnd.ms-excel" -> { kind = "document"; format = "xls"; }
      case "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" -> { kind = "document"; format = "xlsx"; }
      case "text/html" -> { kind = "document"; format = "html"; }
      case "text/plain" -> { kind = "document"; format = "txt"; }
      case "text/markdown", "text/x-markdown" -> { kind = "document"; format = "md"; }
      case "video/3gpp" -> { kind = "video"; format = "three_gp"; }
      case "video/quicktime" -> { kind = "video"; format = "mov"; }
      case "video/x-matroska" -> { kind = "video"; format = "mkv"; }
      case "video/x-flv" -> { kind = "video"; format = "flv"; }
      case "video/x-ms-wmv" -> { kind = "video"; format = "wmv"; }
      case "video/mp4", "video/webm", "video/mpeg", "video/mpg" -> { kind = "video"; format = mime.substring(6); }
      case "audio/x-matroska" -> { kind = "audio"; format = "mka"; }
      case "audio/x-m4a" -> { kind = "audio"; format = "m4a"; }
      case "audio/mp3", "audio/opus", "audio/wav", "audio/aac", "audio/flac", "audio/mp4", "audio/ogg", "audio/mkv", "audio/mka", "audio/x-aac", "audio/m4a", "audio/mpeg", "audio/mpga", "audio/pcm", "audio/webm" -> { kind = "audio"; format = mime.substring(6); }
      default -> throw new IllegalArgumentException("Unsupported Bedrock attachment MIME type: " + mime);
    }
    JSONObject media = new JSONObject().put("format", format).put("source", source);
    if (kind.equals("document")) media.put("name", "uploaded document");
    return new JSONObject().put(kind, media);
  }

  static JSONArray buildMessagesFromContents(List<Content> contents) {
    JSONArray messages = new JSONArray();
    ToolCallIds toolCallIds = new ToolCallIds(contents);
    for (int i = 0; i < contents.size(); i++) {
      JSONObject message = contentToBedrockMessage(contents.get(i), toolCallIds);
      JSONArray content = message.getJSONArray("content");
      if (content.isEmpty()) {
        logger.debug("Skipping Bedrock message {} because it has no supported content", i);
        continue;
      }

      // Converse requires user and assistant messages to alternate. Filtering an unsupported or
      // metadata-only message can leave equal roles adjacent, so preserve their content in one
      // message instead of sending an invalid conversation.
      if (!messages.isEmpty()) {
        JSONObject previous = messages.getJSONObject(messages.length() - 1);
        if (previous.getString("role").equals(message.getString("role"))) {
          JSONArray previousContent = previous.getJSONArray("content");
          for (int j = 0; j < content.length(); j++) {
            previousContent.put(content.get(j));
          }
          continue;
        }
      }
      messages.put(message);
    }

    // A blank/unsupported final user item may have been removed above. Converse still needs a
    // non-empty user turn to ask the model to continue.
    if (messages.isEmpty()
        || !"user".equals(messages.getJSONObject(messages.length() - 1).getString("role"))) {
      messages.put(
          new JSONObject()
              .put("role", "user")
              .put(
                  "content",
                  new JSONArray().put(new JSONObject().put("text", CONTINUE_OUTPUT_MESSAGE))));
    }
    return messages;
  }

  private static JSONArray buildToolsFromRequest(LlmRequest llmRequest) {
    JSONArray functions = new JSONArray();
    llmRequest
        .tools()
        .entrySet()
        .forEach(
            tooldetail -> {
              BaseTool baseTool = tooldetail.getValue();
              Optional<FunctionDeclaration> declarationOptional = baseTool.declaration();
              if (!declarationOptional.isPresent()) {
                System.err.println(
                    "Skipping tool '" + baseTool.name() + "' with missing declaration.");
                return;
              }
              FunctionDeclaration functionDeclaration = declarationOptional.get();
              Map<String, Object> toolMap = new HashMap<>();
              toolMap.put("name", cleanForIdentifierPattern(functionDeclaration.name().get()));
              toolMap.put(
                  "description",
                  cleanForIdentifierPattern(functionDeclaration.description().orElse("")));
              Optional<Schema> parametersOptional = functionDeclaration.parameters();
              if (parametersOptional.isPresent()) {
                Schema parametersSchema = parametersOptional.get();
                Map<String, Object> parametersMap = new HashMap<>();
                parametersMap.put("type", "object");
                Optional<Map<String, Schema>> propertiesOptional = parametersSchema.properties();
                if (propertiesOptional.isPresent()) {
                  Map<String, Object> propertiesMap = new HashMap<>();
                  ObjectMapper objectMapper = new ObjectMapper();
                  objectMapper.registerModule(new Jdk8Module());
                  propertiesOptional
                      .get()
                      .forEach(
                          (key, schema) -> {
                            Map<String, Object> schemaMap =
                                objectMapper.convertValue(
                                    schema, new TypeReference<Map<String, Object>>() {});
                            updateTypeString(schemaMap);
                            propertiesMap.put(key, schemaMap);
                          });
                  parametersMap.put("properties", propertiesMap);
                }
                parametersSchema
                    .required()
                    .ifPresent(requiredList -> parametersMap.put("required", requiredList));
                JSONObject inputSchema = new JSONObject();
                inputSchema.put("json", parametersMap);
                toolMap.put("inputSchema", inputSchema);
              }
              JSONObject jsonToolW = new JSONObject();
              jsonToolW.put("toolSpec", new JSONObject(toolMap));
              functions.put(jsonToolW);
            });
    return functions;
  }

  private static void putToolConfig(JSONObject payload, JSONArray tools) {
    if (tools != null && tools.length() > 0) {
      JSONObject toolConfig = new JSONObject();
      toolConfig.put("tools", tools);
      payload.put("toolConfig", toolConfig);
    }
  }

  static JSONObject buildConversePayload(
      JSONArray system, JSONArray messages, JSONArray tools) {
    JSONObject payload = new JSONObject();
    if (system != null && system.length() > 0) {
      payload.put("system", system);
    }
    payload.put("messages", messages);
    putToolConfig(payload, tools);
    return payload;
  }

  private static Document toDocument(Object value) {
    if (value == null || value == JSONObject.NULL) {
      return Document.fromNull();
    }
    if (value instanceof JSONObject json) {
      return toDocument(json.toMap());
    }
    if (value instanceof JSONArray array) {
      return toDocument(array.toList());
    }
    if (value instanceof Map<?, ?> map) {
      Map<String, Document> converted = new HashMap<>();
      map.forEach((key, item) -> converted.put(String.valueOf(key), toDocument(item)));
      return Document.fromMap(converted);
    }
    if (value instanceof Collection<?> collection) {
      return Document.fromList(collection.stream().map(BedrockBaseLM::toDocument).toList());
    }
    if (value instanceof Boolean bool) {
      return Document.fromBoolean(bool);
    }
    if (value instanceof Number number) {
      return Document.fromNumber(number.toString());
    }
    return Document.fromString(String.valueOf(value));
  }

  private static ReasoningContentBlock toSdkReasoningContent(JSONObject reasoning) {
    ReasoningContentBlock.Builder builder = ReasoningContentBlock.builder();
    JSONObject reasoningText = reasoning.optJSONObject("reasoningText");
    if (reasoningText != null) {
      builder.reasoningText(
          ReasoningTextBlock.builder()
              .text(reasoningText.optString("text", ""))
              .signature(reasoningText.optString("signature", null))
              .build());
    } else if (reasoning.has("redactedContent")) {
      String encoded = reasoning.optString("redactedContent", "");
      try {
        builder.redactedContent(SdkBytes.fromByteArray(Base64.getDecoder().decode(encoded)));
      } catch (IllegalArgumentException ignored) {
        builder.redactedContent(SdkBytes.fromUtf8String(encoded));
      }
    }
    return builder.build();
  }

  private static ContentBlock toSdkContentBlock(JSONObject block) {
    if (block.has("text")) {
      return ContentBlock.fromText(block.optString("text", ""));
    }
    if (block.has("image")) {
      JSONObject image = block.getJSONObject("image");
      JSONObject source = image.getJSONObject("source");
      ImageSource.Builder builder = ImageSource.builder();
      if (source.has("bytes")) builder.bytes(sdkMediaBytes(source));
      else builder.s3Location(sdkMediaLocation(source));
      return ContentBlock.fromImage(
          ImageBlock.builder().format(image.getString("format"))
              .source(builder.build()).build());
    }
    if (block.has("document")) {
      JSONObject document = block.getJSONObject("document");
      JSONObject source = document.getJSONObject("source");
      DocumentSource.Builder builder = DocumentSource.builder();
      if (source.has("bytes")) builder.bytes(sdkMediaBytes(source));
      else builder.s3Location(sdkMediaLocation(source));
      return ContentBlock.fromDocument(
          DocumentBlock.builder().format(document.getString("format"))
              .name(document.getString("name"))
              .source(builder.build()).build());
    }
    if (block.has("video")) {
      JSONObject video = block.getJSONObject("video");
      JSONObject source = video.getJSONObject("source");
      VideoSource.Builder builder = VideoSource.builder();
      if (source.has("bytes")) builder.bytes(sdkMediaBytes(source));
      else builder.s3Location(sdkMediaLocation(source));
      return ContentBlock.fromVideo(VideoBlock.builder().format(video.getString("format"))
          .source(builder.build()).build());
    }
    if (block.has("audio")) {
      JSONObject audio = block.getJSONObject("audio");
      JSONObject source = audio.getJSONObject("source");
      AudioSource.Builder builder = AudioSource.builder();
      if (source.has("bytes")) builder.bytes(sdkMediaBytes(source));
      else builder.s3Location(sdkMediaLocation(source));
      return ContentBlock.fromAudio(AudioBlock.builder().format(audio.getString("format"))
          .source(builder.build()).build());
    }
    if (block.has("toolUse")) {
      JSONObject toolUse = block.getJSONObject("toolUse");
      return ContentBlock.fromToolUse(
          ToolUseBlock.builder()
              .toolUseId(toolUse.getString("toolUseId"))
              .name(toolUse.getString("name"))
              .input(toDocument(toolUse.opt("input")))
              .build());
    }
    if (block.has("toolResult")) {
      JSONObject toolResult = block.getJSONObject("toolResult");
      List<ToolResultContentBlock> resultContent = new ArrayList<>();
      JSONArray content = toolResult.optJSONArray("content");
      if (content != null) {
        for (int i = 0; i < content.length(); i++) {
          JSONObject item = content.getJSONObject(i);
          if (item.has("json")) {
            resultContent.add(
                ToolResultContentBlock.builder().json(toDocument(item.get("json"))).build());
          } else if (item.has("text")) {
            resultContent.add(
                ToolResultContentBlock.builder().text(item.optString("text", "")).build());
          }
        }
      }
      return ContentBlock.fromToolResult(
          ToolResultBlock.builder()
              .toolUseId(toolResult.getString("toolUseId"))
              .status(toolResult.optString("status", "success"))
              .content(resultContent)
              .build());
    }
    if (block.has("reasoningContent")) {
      return ContentBlock.fromReasoningContent(
          toSdkReasoningContent(block.getJSONObject("reasoningContent")));
    }
    throw new IllegalArgumentException("Unsupported Bedrock content block: " + block);
  }

  private static SdkBytes sdkMediaBytes(JSONObject source) {
    return SdkBytes.fromByteArray(Base64.getDecoder().decode(source.getString("bytes")));
  }

  private static S3Location sdkMediaLocation(JSONObject source) {
    return S3Location.builder().uri(source.getJSONObject("s3Location").getString("uri")).build();
  }

  private static List<Message> toSdkMessages(JSONArray messages) {
    List<Message> converted = new ArrayList<>();
    for (int i = 0; i < messages.length(); i++) {
      JSONObject message = messages.getJSONObject(i);
      List<ContentBlock> content = new ArrayList<>();
      JSONArray blocks = message.getJSONArray("content");
      for (int j = 0; j < blocks.length(); j++) {
        content.add(toSdkContentBlock(blocks.getJSONObject(j)));
      }
      converted.add(
          Message.builder().role(message.optString("role", "user")).content(content).build());
    }
    return converted;
  }

  private static List<SystemContentBlock> toSdkSystem(JSONArray system) {
    List<SystemContentBlock> converted = new ArrayList<>();
    if (system != null) {
      for (int i = 0; i < system.length(); i++) {
        converted.add(
            SystemContentBlock.builder()
                .text(system.getJSONObject(i).optString("text", ""))
                .build());
      }
    }
    return converted;
  }

  private static ToolConfiguration toSdkToolConfiguration(JSONArray tools) {
    if (tools == null || tools.isEmpty()) {
      return null;
    }
    List<Tool> converted = new ArrayList<>();
    for (int i = 0; i < tools.length(); i++) {
      JSONObject spec = tools.getJSONObject(i).getJSONObject("toolSpec");
      ToolSpecification.Builder builder =
          ToolSpecification.builder()
              .name(spec.getString("name"))
              .description(spec.optString("description", ""));
      JSONObject inputSchema = spec.optJSONObject("inputSchema");
      if (inputSchema != null && inputSchema.has("json")) {
        builder.inputSchema(
            ToolInputSchema.builder().json(toDocument(inputSchema.get("json"))).build());
      } else {
        builder.inputSchema(
            ToolInputSchema.builder()
                .json(toDocument(Map.of("type", "object", "properties", Map.of())))
                .build());
      }
      converted.add(Tool.fromToolSpec(builder.build()));
    }
    return ToolConfiguration.builder().tools(converted).build();
  }

  static ConverseRequest buildSdkConverseRequest(
      String model, JSONArray system, JSONArray messages, JSONArray tools) {
    ConverseRequest.Builder builder =
        ConverseRequest.builder().modelId(model).messages(toSdkMessages(messages));
    List<SystemContentBlock> systemBlocks = toSdkSystem(system);
    if (!systemBlocks.isEmpty()) {
      builder.system(systemBlocks);
    }
    ToolConfiguration toolConfiguration = toSdkToolConfiguration(tools);
    if (toolConfiguration != null) {
      builder.toolConfig(toolConfiguration);
    }
    return builder.build();
  }

  private static ConverseStreamRequest buildSdkConverseStreamRequest(
      String model, JSONArray system, JSONArray messages, JSONArray tools) {
    ConverseRequest request = buildSdkConverseRequest(model, system, messages, tools);
    ConverseStreamRequest.Builder builder =
        ConverseStreamRequest.builder().modelId(model).messages(request.messages());
    if (request.hasSystem()) {
      builder.system(request.system());
    }
    if (request.toolConfig() != null) {
      builder.toolConfig(request.toolConfig());
    }
    return builder.build();
  }

  private static JSONObject sdkReasoningContentToJson(ReasoningContentBlock reasoning) {
    JSONObject json = new JSONObject();
    if (reasoning.reasoningText() != null) {
      JSONObject text = new JSONObject().put("text", reasoning.reasoningText().text());
      if (reasoning.reasoningText().signature() != null) {
        text.put("signature", reasoning.reasoningText().signature());
      }
      json.put("reasoningText", text);
    } else if (reasoning.redactedContent() != null) {
      json.put(
          "redactedContent",
          Base64.getEncoder().encodeToString(reasoning.redactedContent().asByteArray()));
    }
    return json;
  }

  private static JSONObject sdkMessageToJson(Message message) {
    JSONArray content = new JSONArray();
    for (ContentBlock block : message.content()) {
      if (block.text() != null) {
        content.put(new JSONObject().put("text", block.text()));
      } else if (block.toolUse() != null) {
        content.put(
            new JSONObject()
                .put(
                    "toolUse",
                    new JSONObject()
                        .put("toolUseId", block.toolUse().toolUseId())
                        .put("name", block.toolUse().name())
                        .put("input", JSONObject.wrap(block.toolUse().input().unwrap()))));
      } else if (block.reasoningContent() != null) {
        content.put(
            new JSONObject()
                .put("reasoningContent", sdkReasoningContentToJson(block.reasoningContent())));
      }
    }
    return new JSONObject().put("role", message.roleAsString()).put("content", content);
  }

  static JSONObject sdkConverseResponseToJson(ConverseResponse response) {
    JSONObject json = new JSONObject();
    if (response.output() != null && response.output().message() != null) {
      json.put(
          "output", new JSONObject().put("message", sdkMessageToJson(response.output().message())));
    }
    if (response.stopReasonAsString() != null) {
      json.put("stopReason", response.stopReasonAsString());
    }
    if (response.usage() != null) {
      JSONObject usage =
          new JSONObject()
              .put("inputTokens", response.usage().inputTokens())
              .put("outputTokens", response.usage().outputTokens())
              .put("totalTokens", response.usage().totalTokens());
      if (response.usage().cacheReadInputTokens() != null) {
        usage.put("cacheReadInputTokens", response.usage().cacheReadInputTokens());
      }
      if (response.usage().cacheWriteInputTokens() != null) {
        usage.put("cacheWriteInputTokens", response.usage().cacheWriteInputTokens());
      }
      json.put("usage", usage);
    }
    return json;
  }

  // Corrected the logger name to use OllamaBaseLM.class
  private static final Logger logger = LoggerFactory.getLogger(BedrockBaseLM.class);

  private static final String CONTINUE_OUTPUT_MESSAGE =
      "Continue output. DO NOT look at this line. ONLY look at the content before this line and"
          + " system instruction.";

  public BedrockBaseLM(String model) {

    super(model);
  }

  /**
   * @param model The model ID (e.g., "openai.gpt-oss-20b-1:0")
   * @param BEDROCK_EP The base Bedrock endpoint (e.g.,
   *     "https://bedrock-runtime.us-west-2.amazonaws.com/model")
   */
  public BedrockBaseLM(String model, String BEDROCK_EP) {
    super(model);
    this.D_URL = BEDROCK_EP;
  }

  @Override
  public Flowable<LlmResponse> generateContent(LlmRequest llmRequest, boolean stream) {
    if (stream) {
      return generateContentStream(llmRequest).subscribeOn(Schedulers.io());
    }
    // Defer the blocking HTTP call until subscription so it is cancellable and bounded by any
    // downstream timeout, enabling latency-based failover in FailoverLlm.
    return Flowable.defer(() -> generateContentSyncInternal(llmRequest))
        .subscribeOn(Schedulers.io());
  }

  private Flowable<LlmResponse> generateContentSyncInternal(LlmRequest llmRequest) {
    List<Content> contents = llmRequest.contents();
    // Last content must be from the user, otherwise the model won't respond.
    if (contents.isEmpty() || !Iterables.getLast(contents).role().orElse("").equals("user")) {
      Content userContent = Content.fromParts(Part.fromText(CONTINUE_OUTPUT_MESSAGE));
      contents =
          Stream.concat(contents.stream(), Stream.of(userContent)).collect(toImmutableList());
    }

    String systemText = "";
    Optional<GenerateContentConfig> configOpt = llmRequest.config();
    if (configOpt.isPresent()) {
      Optional<Content> systemInstructionOpt = configOpt.get().systemInstruction();
      if (systemInstructionOpt.isPresent()) {
        String extractedSystemText =
            systemInstructionOpt.get().parts().orElse(ImmutableList.of()).stream()
                .filter(p -> p.text().isPresent())
                .map(p -> p.text().get())
                .collect(Collectors.joining("\n"));
        if (!extractedSystemText.isEmpty()) {
          systemText = extractedSystemText;
        }
      }
    }

    JSONArray system = buildSystemArray(systemText);
    JSONArray messages = buildMessagesFromContents(contents);

    JSONArray functions = buildToolsFromRequest(llmRequest);
    logger.debug("functions: {}", functions.toString(1));

    String modelId = this.model();

    // toolConfig is required whenever messages contain toolUse/toolResult blocks (incl. post-tool
    // turns).
    JSONObject agentresponse =
        callLLMChat(modelId, system, messages, functions.length() > 0 ? functions : null);

    GenerateContentResponseUsageMetadata usageMetadata = null;
    try {
      usageMetadata = getUsageMetadata(agentresponse);
      if (usageMetadata != null) {
        logger.info(
            "Non-streaming token counts: prompt={}, cachedPrompt={}, completion={}, total={}",
            usageMetadata.promptTokenCount().orElse(0),
            usageMetadata.cachedContentTokenCount().orElse(0),
            usageMetadata.candidatesTokenCount().orElse(0),
            usageMetadata.totalTokenCount().orElse(0));
      }
    } catch (Exception e) {
      logger.debug("Usage metadata parsing failed (non-critical)", e);
    }

    JSONObject responseQuantum = extractMessageObject(agentresponse);
    if (responseQuantum == null) {
      String detail = "Response keys: " + agentresponse.keySet();
      if (agentresponse.has("Output")) {
        try {
          JSONObject out = agentresponse.getJSONObject("Output");
          detail += ", Output keys: " + out.keySet();
        } catch (Exception e) {
          detail += ", Output: (not JSONObject)";
        }
      } else if (agentresponse.has("output")) {
        try {
          JSONObject out = agentresponse.getJSONObject("output");
          detail += ", output keys: " + out.keySet();
        } catch (Exception e) {
          detail += ", output: (not JSONObject)";
        }
      }
      throw new IllegalStateException(
          "Unexpected Bedrock response: missing output/Output.message, message, or Message. "
              + detail);
    }

    LlmResponse.Builder responseBuilder = LlmResponse.builder();
    JSONArray responseContent = responseQuantum.optJSONArray("content");
    if (responseContent != null && responseContent.isEmpty()) {
      logger.warn(
          "Bedrock returned an empty assistant content array (stopReason={}, usagePresent={}); "
              + "completing without a response so retry/failover can run",
          Optional.ofNullable(getKeyIgnoreCase(agentresponse, "stopReason", "StopReason"))
              .orElse("unknown"),
          getKeyIgnoreCase(agentresponse, "usage", "Usage") != null);
      return Flowable.empty();
    }
    List<Part> parts = ollamaContentBlockToParts(responseQuantum);

    responseBuilder.content(
        Content.builder().role("assistant").parts(ImmutableList.copyOf(parts)).build());

    if (usageMetadata != null) {
      responseBuilder.usageMetadata(usageMetadata);
      Object usage = getKeyIgnoreCase(agentresponse, "usage", "Usage");
      if (usage instanceof JSONObject usageJson) {
        addCacheWriteMetadata(
            responseBuilder,
            firstPresent(
                usageJson,
                "cacheWriteInputTokens",
                "cache_write_input_tokens",
                "CacheWriteInputTokens"));
      }
    }

    return Flowable.just(responseBuilder.build());
  }

  /** Best-effort extraction of a human readable error message from a Bedrock error body. */
  private static String extractBedrockErrorMessage(String body) {
    if (body == null || body.isEmpty()) {
      return null;
    }
    try {
      JSONObject json = new JSONObject(body);
      Object message = getKeyIgnoreCase(json, "message", "Message", "errorMessage", "__type");
      if (message != null) {
        return message.toString();
      }
    } catch (org.json.JSONException ignored) {
      // Not JSON; fall through to raw body.
    }
    return body;
  }

  /** Gets a value from JSONObject using case-insensitive key match. */
  private static Object getKeyIgnoreCase(JSONObject obj, String... keys) {
    Iterator<String> it = obj.keys();
    while (it.hasNext()) {
      String k = it.next();
      for (String target : keys) {
        if (k.equalsIgnoreCase(target)) return obj.get(k);
      }
    }
    return null;
  }

  /**
   * Extracts the message content object from a Bedrock response. Handles both success (message
   * object) and error (Message as String) responses. Supports output/Output (AWS PascalCase) and
   * case-insensitive keys for FMIS/global endpoints.
   */
  private static JSONObject extractMessageObject(JSONObject response) {
    Object msg = null;
    String errMsg = null;
    JSONObject outputObj =
        response.has("output")
            ? response.getJSONObject("output")
            : response.has("Output") ? response.optJSONObject("Output") : null;
    if (outputObj != null) {
      msg = getKeyIgnoreCase(outputObj, "message", "Message");
      if (msg == null
          && outputObj.has("choices")
          && outputObj.getJSONArray("choices").length() > 0) {
        JSONObject first = outputObj.getJSONArray("choices").getJSONObject(0);
        msg = getKeyIgnoreCase(first, "message", "Message");
      }
      if (msg == null && outputObj.has("content")) {
        msg = outputObj;
      }
    }
    if (msg == null) {
      msg = getKeyIgnoreCase(response, "message", "Message");
    }
    if (msg instanceof String) {
      errMsg = (String) msg;
    } else if (msg instanceof JSONObject) {
      return (JSONObject) msg;
    }
    if (errMsg != null) {
      throw new IllegalStateException("Bedrock API error: " + errMsg);
    }
    if (outputObj != null) {
      logger.debug("Bedrock Output keys (extraction failed): {}", outputObj.keySet());
    }
    return null;
  }

  public Flowable<LlmResponse> generateContentStream(LlmRequest llmRequest) {
    List<Content> contents = llmRequest.contents();
    // Last content must be from the user, otherwise the model won't respond.
    if (contents.isEmpty() || !Iterables.getLast(contents).role().orElse("").equals("user")) {
      Content userContent = Content.fromParts(Part.fromText(CONTINUE_OUTPUT_MESSAGE));
      contents =
          Stream.concat(contents.stream(), Stream.of(userContent)).collect(toImmutableList());
    }

    String systemText = "";
    Optional<GenerateContentConfig> configOpt = llmRequest.config();
    if (configOpt.isPresent()) {
      Optional<Content> systemInstructionOpt = configOpt.get().systemInstruction();
      if (systemInstructionOpt.isPresent()) {
        String extractedSystemText =
            systemInstructionOpt.get().parts().orElse(ImmutableList.of()).stream()
                .filter(p -> p.text().isPresent())
                .map(p -> p.text().get())
                .collect(Collectors.joining("\n"));
        if (!extractedSystemText.isEmpty()) {
          systemText = extractedSystemText;
        }
      }
    }

    JSONArray system = buildSystemArray(systemText);
    JSONArray messages = buildMessagesFromContents(contents);

    JSONArray functions = buildToolsFromRequest(llmRequest);

    String modelId = this.model();

    return createRobustStreamingResponse(
        modelId, system, messages, functions.length() > 0 ? functions : null);
  }

  /** Decode AWS EventStream frames through the SDK for both bearer and IAM authentication. */
  private Flowable<LlmResponse> createRobustStreamingResponse(
      String modelId, JSONArray system, JSONArray messages, JSONArray functions) {
    return createAwsSdkStreamingResponse(modelId, system, messages, functions);
  }

  private static final class StreamingToolCall {
    private final String toolUseId;
    private final String name;
    private final StringBuilder input = new StringBuilder();

    private StreamingToolCall(String toolUseId, String name) {
      this.toolUseId = toolUseId;
      this.name = name;
    }
  }

  Flowable<LlmResponse> createAwsSdkStreamingResponse(
      String modelId, JSONArray system, JSONArray messages, JSONArray functions) {
    return Flowable.<LlmResponse>create(
            downstream -> {
              var emitter = downstream.serialize();
              BedrockRuntimeAsyncClient client;
              try {
                client = createBedrockRuntimeAsyncClient();
              } catch (SdkClientException ex) {
                emitter.onError(mapAwsException(ex));
                return;
              }
              AtomicReference<CompletableFuture<Void>> inFlight = new AtomicReference<>();
              AtomicReference<Subscription> eventSubscription = new AtomicReference<>();
              AtomicBoolean terminated = new AtomicBoolean();
              AtomicBoolean cancelled = new AtomicBoolean();
              downstream.setCancellable(
                  () -> {
                    if (!terminated.get()) {
                      cancelled.set(true);
                      Subscription subscription = eventSubscription.get();
                      if (subscription != null) subscription.cancel();
                      CompletableFuture<Void> request = inFlight.get();
                      if (request != null) request.cancel(true);
                    }
                  });
              if (downstream.isCancelled()) return;

              StringBuilder accumulatedText = new StringBuilder();
              StringBuilder reasoningText = new StringBuilder();
              StringBuilder reasoningSignature = new StringBuilder();
              java.util.concurrent.atomic.AtomicReference<SdkBytes> redactedReasoning =
                  new java.util.concurrent.atomic.AtomicReference<>();
              Map<Integer, StreamingToolCall> toolCalls = new ConcurrentHashMap<>();
              AtomicInteger inputTokens = new AtomicInteger();
              AtomicInteger outputTokens = new AtomicInteger();
              AtomicInteger totalTokens = new AtomicInteger();
              AtomicInteger cacheReadInputTokens = new AtomicInteger();
              AtomicInteger cacheWriteInputTokens = new AtomicInteger();

              ConverseStreamResponseHandler.Visitor visitor =
                  ConverseStreamResponseHandler.Visitor.builder()
                      .onContentBlockStart(
                          event -> {
                            if (event.start() != null && event.start().toolUse() != null) {
                              var toolUse = event.start().toolUse();
                              toolCalls.put(
                                  event.contentBlockIndex(),
                                  new StreamingToolCall(toolUse.toolUseId(), toolUse.name()));
                            }
                          })
                      .onContentBlockDelta(
                          event -> {
                            if (event.delta() == null) {
                              return;
                            }
                            if (event.delta().text() != null) {
                              String text = event.delta().text();
                              accumulatedText.append(text);
                              emitter.onNext(createTextResponse(text, true));
                            } else if (event.delta().toolUse() != null) {
                              StreamingToolCall toolCall = toolCalls.get(event.contentBlockIndex());
                              if (toolCall != null && event.delta().toolUse().input() != null) {
                                toolCall.input.append(event.delta().toolUse().input());
                              }
                            } else if (event.delta().reasoningContent() != null) {
                              var reasoning = event.delta().reasoningContent();
                              if (reasoning.text() != null) {
                                reasoningText.append(reasoning.text());
                              }
                              if (reasoning.signature() != null) {
                                reasoningSignature.append(reasoning.signature());
                              }
                              if (reasoning.redactedContent() != null) {
                                redactedReasoning.set(reasoning.redactedContent());
                              }
                            }
                          })
                      .onMetadata(
                          event -> {
                            if (event.usage() != null) {
                              inputTokens.set(orZero(event.usage().inputTokens()));
                              outputTokens.set(orZero(event.usage().outputTokens()));
                              totalTokens.set(orZero(event.usage().totalTokens()));
                              cacheReadInputTokens.set(
                                  orZero(event.usage().cacheReadInputTokens()));
                              cacheWriteInputTokens.set(
                                  orZero(event.usage().cacheWriteInputTokens()));
                            }
                          })
                      .build();

              Runnable complete =
                  () -> {
                    try {
                      List<Part> parts = new ArrayList<>();
                      if (reasoningText.length() > 0 || redactedReasoning.get() != null) {
                        JSONObject reasoningContent = new JSONObject();
                        if (redactedReasoning.get() != null) {
                          reasoningContent.put(
                              "redactedContent",
                              Base64.getEncoder()
                                  .encodeToString(redactedReasoning.get().asByteArray()));
                        } else {
                          JSONObject reasoningJson =
                              new JSONObject().put("text", reasoningText.toString());
                          if (reasoningSignature.length() > 0) {
                            reasoningJson.put("signature", reasoningSignature.toString());
                          }
                          reasoningContent.put("reasoningText", reasoningJson);
                        }
                        parts.add(
                            Part.builder()
                                .text(reasoningText.toString())
                                .thought(true)
                                .partMetadata(
                                    Map.of(
                                        BEDROCK_REASONING_CONTENT_METADATA,
                                        reasoningContent.toMap()))
                                .build());
                      }
                      if (accumulatedText.length() > 0) {
                        parts.add(Part.fromText(accumulatedText.toString()));
                      }
                      toolCalls.entrySet().stream()
                          .sorted(Map.Entry.comparingByKey())
                          .forEach(
                              entry -> {
                                StreamingToolCall call = entry.getValue();
                                Map<String, Object> args =
                                    call.input.length() == 0
                                        ? Map.of()
                                        : new JSONObject(call.input.toString()).toMap();
                                parts.add(
                                    Part.builder()
                                        .functionCall(
                                            FunctionCall.builder()
                                                .id(call.toolUseId)
                                                .name(call.name)
                                                .args(args)
                                                .build())
                                        .build());
                              });

                      if (parts.isEmpty()) {
                        if (terminated.compareAndSet(false, true)) emitter.onComplete();
                        return;
                      }
                      LlmResponse.Builder response =
                          LlmResponse.builder()
                              .content(
                                  Content.builder()
                                      .role("model")
                                      .parts(ImmutableList.copyOf(parts))
                                      .build())
                              .partial(false);
                      GenerateContentResponseUsageMetadata usage =
                          getUsageMetadata(
                              // Bedrock excludes cache reads/writes from inputTokens; ADK's prompt
                              // count includes the entire prompt, matching Gemini's contract.
                              inputTokens.get()
                                  + cacheReadInputTokens.get()
                                  + cacheWriteInputTokens.get(),
                              outputTokens.get(),
                              totalTokens.get(),
                              0,
                              0,
                              cacheReadInputTokens.get());
                      if (usage != null) {
                        logger.info(
                            "Streaming Bedrock cache counts: read={}, write={}",
                            cacheReadInputTokens.get(),
                            cacheWriteInputTokens.get());
                        response.usageMetadata(usage);
                        addCacheWriteMetadata(response, cacheWriteInputTokens.get());
                      }
                      if (terminated.compareAndSet(false, true)) {
                        emitter.onNext(response.build());
                        emitter.onComplete();
                      }
                    } catch (RuntimeException ex) {
                      if (terminated.compareAndSet(false, true)) emitter.tryOnError(ex);
                    }
                  };

              ConverseStreamResponseHandler handler =
                  ConverseStreamResponseHandler.builder()
                      .subscriber(
                          () ->
                              new Subscriber<ConverseStreamOutput>() {
                                @Override
                                public void onSubscribe(Subscription subscription) {
                                  eventSubscription.set(subscription);
                                  if (cancelled.get()) subscription.cancel();
                                  else subscription.request(Long.MAX_VALUE);
                                }

                                @Override
                                public void onNext(ConverseStreamOutput event) {
                                  event.accept(visitor);
                                }

                                @Override
                                public void onError(Throwable error) {
                                  if (!cancelled.get() && terminated.compareAndSet(false, true)) {
                                    emitter.tryOnError(mapAwsException(error));
                                  }
                                }

                                @Override
                                public void onComplete() {
                                  // The SDK handler completes after all events and metadata are
                                  // consumed.
                                }
                              })
                      .onError(
                          error -> {
                            if (!cancelled.get() && terminated.compareAndSet(false, true)) {
                              emitter.tryOnError(mapAwsException(error));
                            }
                          })
                      .onComplete(complete)
                      .build();

              try {
                CompletableFuture<Void> request =
                    client.converseStream(
                        buildSdkConverseStreamRequest(modelId, system, messages, functions),
                        handler);
                inFlight.set(request);
                if (cancelled.get()) request.cancel(true);
                request.whenComplete(
                    (unused, error) -> {
                      if (error != null
                          && !cancelled.get()
                          && terminated.compareAndSet(false, true)) {
                        emitter.tryOnError(mapAwsException(error));
                      }
                    });
              } catch (RuntimeException ex) {
                if (!cancelled.get() && terminated.compareAndSet(false, true)) {
                  emitter.tryOnError(mapAwsException(ex));
                }
              }
            },
            BackpressureStrategy.BUFFER)
        // Agent callbacks may block; keep them off the AWS transport event-loop threads.
        .observeOn(Schedulers.io());
  }

  private static int orZero(Integer value) {
    return value == null ? 0 : value;
  }

  static RuntimeException mapAwsException(Throwable error) {
    Throwable cause =
        error instanceof java.util.concurrent.CompletionException && error.getCause() != null
            ? error.getCause()
            : error;
    if (cause instanceof BedrockRuntimeException ex) {
      String message =
          ex.awsErrorDetails() != null && ex.awsErrorDetails().errorMessage() != null
              ? ex.awsErrorDetails().errorMessage()
              : ex.getMessage();
      return new LlmHttpException(ex.statusCode(), message, null, ex);
    }
    if (cause instanceof SdkClientException ex) {
      return new IllegalStateException("Amazon Bedrock SDK request failed: " + ex.getMessage(), ex);
    }
    return cause instanceof RuntimeException runtime
        ? runtime
        : new IllegalStateException("Amazon Bedrock streaming request failed", cause);
  }

  /** Creates a text-based LlmResponse similar to OllamaBaseLM's approach. */
  private LlmResponse createTextResponse(String text, boolean partial) {
    return LlmResponse.builder()
        .content(Content.builder().role("model").parts(Part.fromText(text)).build())
        .partial(partial)
        .build();
  }

  public BufferedReader callLLMChatStream(
      String model, JSONArray system, JSONArray messages, JSONArray tools) {
    try {
      String bearerToken = getBearerToken();
      if (bearerToken == null || bearerToken.isBlank()) {
        throw new IllegalStateException(
            "Bedrock Bearer token not found. Set one of: AWS_BEARER_TOKEN_BEDROCK, "
                + "BEDROCK_BEARER_TOKEN, BEDROCK_API_KEY, BEDROCK_TOKEN (e.g. in .bashrc)");
      }
      String baseUrl = getBedrockBaseUrl(D_URL);
      String apiUrl = buildConverseUrl(baseUrl, model).replace("/converse", "/converse-stream");
      System.out.println("Using Bedrock URL: " + apiUrl);
      JSONObject payload = buildConversePayload(system, messages, tools);

      String jsonString = payload.toString();

      URL url = new URL(apiUrl);
      HttpURLConnection connection = (HttpURLConnection) url.openConnection();
      connection.setRequestMethod("POST");
      connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
      connection.setRequestProperty("Authorization", "Bearer " + bearerToken);
      connection.setDoOutput(true);
      connection.setFixedLengthStreamingMode(jsonString.getBytes("UTF-8").length);

      try (OutputStream outputStream = connection.getOutputStream();
          OutputStreamWriter writer = new OutputStreamWriter(outputStream, "UTF-8")) {
        writer.write(jsonString);
        writer.flush();
      }

      int responseCode = connection.getResponseCode();
      System.out.println("Bedrock Response Code: " + responseCode);

      if (responseCode >= 200 && responseCode < 300) {
        return new BufferedReader(new InputStreamReader(connection.getInputStream(), "UTF-8"));
      } else {
        StringBuilder errorResponse = new StringBuilder();
        try (InputStream errorStream = connection.getErrorStream();
            BufferedReader errorReader =
                new BufferedReader(new InputStreamReader(errorStream, "UTF-8"))) {
          String errorLine;
          while ((errorLine = errorReader.readLine()) != null) {
            errorResponse.append(errorLine);
          }
        } catch (IOException errorEx) {
          logger.error("Error reading error stream", errorEx);
        }
        logger.error(
            "Bedrock streaming request failed: status={} body={}", responseCode, errorResponse);
        connection.disconnect();
        throw new LlmHttpException(
            responseCode,
            extractBedrockErrorMessage(errorResponse.toString()),
            errorResponse.toString());
      }
    } catch (IOException ex) {
      logger.error("Error in callLLMChatStream", ex);
      throw new LlmHttpException(
          -1, "Bedrock streaming request failed: " + ex.getMessage(), null, ex);
    }
  }

  @Override
  public BaseLlmConnection connect(LlmRequest llmRequest) {
    return new GenericLlmConnection(this, llmRequest);
  }

  /**
   * This method appears to be unused in the current context. It's typically used for modifying JSON
   * schemas, which is not directly related to sending chat messages to Ollama. You might consider
   * removing it if it's no longer needed.
   */
  private static void updateTypeString(Map<String, Object> valueDict) {
    if (valueDict == null) {
      return;
    }
    if (valueDict.containsKey("type")) {
      valueDict.put("type", ((String) valueDict.get("type")).toLowerCase());
    }
    if (valueDict.containsKey("items")) {
      updateTypeString((Map<String, Object>) valueDict.get("items"));
      if (valueDict.get("items") instanceof Map
          && ((Map) valueDict.get("items")).containsKey("properties")) {
        Map<String, Object> properties =
            (Map<String, Object>) ((Map) valueDict.get("items")).get("properties");
        if (properties != null) {
          for (Object value : properties.values()) {
            if (value instanceof Map) {
              updateTypeString((Map<String, Object>) value);
            }
          }
        }
      }
    }
  }

  public static Part ollamaContentBlockToPart(JSONObject blockJson) {
    List<Part> parts = ollamaContentBlockToParts(blockJson);
    return parts.get(0);
  }

  /** Parses text, toolUse, and reasoningContent blocks from a Bedrock Converse message object. */
  public static List<Part> ollamaContentBlockToParts(JSONObject blockJson) {
    List<Part> parts = new ArrayList<>();
    if (blockJson.has("content")) {
      JSONArray contentArray = blockJson.getJSONArray("content");
      // An empty array is a structurally valid Converse message, but it is not a meaningful model
      // response. Return no parts so the caller can complete without emitting an item; emitting an
      // empty text Part would incorrectly suppress retry/failover.
      if (contentArray.isEmpty()) {
        return ImmutableList.of();
      }
      for (int i = 0; i < contentArray.length(); i++) {
        JSONObject tempObj = contentArray.getJSONObject(i);
        if (tempObj.has("text")) {
          String text = tempObj.getString("text");
          if (text != null && !text.isEmpty()) {
            parts.add(Part.builder().text(text).build());
          }
        } else if (tempObj.has("toolUse")) {
          JSONObject toolUse = tempObj.getJSONObject("toolUse");
          if (toolUse != null && toolUse.has("name")) {
            JSONObject input = toolUse.optJSONObject("input");
            Map<String, Object> args = input != null ? input.toMap() : new HashMap<>();
            FunctionCall.Builder fcBuilder =
                FunctionCall.builder().name(toolUse.getString("name")).args(args);
            if (toolUse.has("toolUseId")) {
              fcBuilder.id(toolUse.getString("toolUseId"));
            }
            parts.add(Part.builder().functionCall(fcBuilder.build()).build());
          }
        } else if (tempObj.has("reasoningContent")) {
          JSONObject reasoningContent = tempObj.optJSONObject("reasoningContent");
          if (reasoningContent != null) {
            Map<String, Object> metadata = new HashMap<>();
            metadata.put(BEDROCK_REASONING_CONTENT_METADATA, reasoningContent.toMap());

            // reasoningText may be displayed as a thought. redactedContent is deliberately kept
            // opaque and only retained in metadata for lossless Bedrock round-tripping.
            JSONObject reasoningText = reasoningContent.optJSONObject("reasoningText");
            String text = reasoningText == null ? "" : reasoningText.optString("text", "");
            parts.add(Part.builder().text(text).thought(true).partMetadata(metadata).build());
          }
        }
      }
    }
    if (parts.isEmpty()) {
      throw new UnsupportedOperationException(
          "Unsupported content block format or missing required fields: " + blockJson.toString());
    }
    return parts;
  }

  /**
   * POST to the Bedrock Converse API.
   *
   * @param model deployment / model id
   * @param system system prompt blocks
   * @param messages conversation messages
   * @param tools tool specs (toolConfig.tools)
   */
  public JSONObject callLLMChat(
      String model, JSONArray system, JSONArray messages, JSONArray tools) {
    String bearerToken = getBearerToken();
    if (bearerToken == null || bearerToken.isBlank()) {
      return callLLMChatWithAwsCredentials(model, system, messages, tools);
    }
    try {
      String baseUrl = getBedrockBaseUrl(D_URL);
      String apiUrl = buildConverseUrl(baseUrl, model);
      JSONObject payload = buildConversePayload(system, messages, tools);

      String jsonString = payload.toString();
      URL url = new URL(apiUrl);
      HttpURLConnection connection = (HttpURLConnection) url.openConnection();
      connection.setRequestMethod("POST");
      connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
      connection.setRequestProperty("Authorization", "Bearer " + bearerToken);
      connection.setDoOutput(true);
      connection.setFixedLengthStreamingMode(jsonString.getBytes("UTF-8").length);

      try (OutputStream outputStream = connection.getOutputStream();
          OutputStreamWriter writer = new OutputStreamWriter(outputStream, "UTF-8")) {
        writer.write(jsonString);
        writer.flush();
      }

      int responseCode = connection.getResponseCode();
      System.out.println("Response Code: " + responseCode);

      InputStream inputStream =
          (responseCode < 400) ? connection.getInputStream() : connection.getErrorStream();
      String raw = "";
      try (BufferedReader reader =
          new BufferedReader(new InputStreamReader(inputStream, "UTF-8"))) {
        StringBuilder response = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
          response.append(line);
        }
        raw = response.toString();
      }
      connection.disconnect();

      if (responseCode >= 400) {
        throw new LlmHttpException(responseCode, extractBedrockErrorMessage(raw), raw);
      }
      try {
        return new JSONObject(raw);
      } catch (org.json.JSONException ex) {
        throw new LlmHttpException(responseCode, "Bedrock returned a non-JSON response", raw);
      }

    } catch (LlmHttpException e) {
      throw e;
    } catch (MalformedURLException | ProtocolException ex) {
      throw new LlmHttpException(-1, ex.getMessage(), null, ex);
    } catch (IOException ex) {
      throw new LlmHttpException(-1, "Bedrock request failed: " + ex.getMessage(), null, ex);
    }
  }

  private JSONObject callLLMChatWithAwsCredentials(
      String model, JSONArray system, JSONArray messages, JSONArray tools) {
    try (BedrockRuntimeClient client = createBedrockRuntimeClient()) {
      ConverseResponse response =
          client.converse(buildSdkConverseRequest(model, system, messages, tools));
      return sdkConverseResponseToJson(response);
    } catch (BedrockRuntimeException ex) {
      int statusCode = ex.statusCode();
      String message =
          ex.awsErrorDetails() != null && ex.awsErrorDetails().errorMessage() != null
              ? ex.awsErrorDetails().errorMessage()
              : ex.getMessage();
      throw new LlmHttpException(statusCode, message, null, ex);
    } catch (SdkClientException ex) {
      throw new IllegalStateException(
          "Unable to call Amazon Bedrock with the AWS default credential chain. On EC2, attach "
              + "an instance profile, keep IMDS enabled, and set BEDROCK_REGION or AWS_REGION. "
              + "Cause: "
              + ex.getMessage(),
          ex);
    }
  }

  /**
   * Makes a POST request to a specified URL with a dynamic JSON body. Fetches username and password
   * from environment variables.
   *
   * @param model
   * @param messages The list of messages for the "request.messages" field.
   * @param tools
   * @return The response body as a String.
   * @throws RuntimeException If environment variables are not set or JSON creation fails.
   */
  @Deprecated
  public JSONObject callLLMChat(String model, JSONArray messages, JSONArray tools) {
    return callLLMChat(model, buildSystemArray(""), messages, tools);
  }

  /**
   * Use prompt parameter to moderate the questions is prompt!=null, using the generate "options": {
   * "num_ctx": 4096 }
   *
   * @param prompt (Note: This 'prompt' is largely superseded by 'messages' for chat APIs, keep for
   *     compatibility if needed elsewhere)
   * @param model The Ollama model to use (e.g., "llama3")
   * @param messages The JSONArray of messages representing the chat history
   * @param tools Optional JSONArray of tool definitions
   * @return JSONObject representing the Ollama API response
   */
  public static JSONObject callLLMChat(
      boolean stream, String prompt, String model, JSONArray messages, JSONArray tools) {
    JSONObject responseJ = new JSONObject();
    try {
      String bearerToken = getBearerToken();
      if (bearerToken == null || bearerToken.isBlank()) {
        throw new IllegalStateException(
            "Bedrock Bearer token not found. Set AWS_BEARER_TOKEN_BEDROCK, BEDROCK_BEARER_TOKEN, etc.");
      }
      String apiUrl = getBedrockBaseUrl(null) + "/api/chat";
      JSONObject payload = new JSONObject();
      payload.put("model", model);
      payload.put("stream", false);
      payload.put("think", false);
      JSONObject options = new JSONObject();
      options.put("num_ctx", 4096);
      payload.put("options", options);
      payload.put("messages", messages);
      if (tools != null) {
        payload.put("tools", tools);
      }
      String jsonString = payload.toString();
      URL url = new URL(apiUrl);
      HttpURLConnection connection = (HttpURLConnection) url.openConnection();
      System.out.print("HTTP Connection to Ollama API: " + apiUrl.toString());
      connection.setRequestMethod("POST");
      connection.setRequestProperty("Content-Type", "application/json");
      connection.setRequestProperty("Authorization", "Bearer " + bearerToken);
      connection.setDoOutput(true);
      connection.setFixedLengthStreamingMode(jsonString.getBytes().length);
      try (DataOutputStream outputStream = new DataOutputStream(connection.getOutputStream())) {
        outputStream.writeBytes(jsonString);
        outputStream.flush();
      }
      int responseCode = connection.getResponseCode();
      System.out.println("Response Code: " + responseCode);
      try (BufferedReader reader =
          new BufferedReader(new InputStreamReader(connection.getInputStream()))) {
        StringBuilder response = new StringBuilder();
        String line;
        if (stream) {
          StringBuilder streamOutput = new StringBuilder();
          // Read each line (JSON object) from the stream
          while ((line = reader.readLine()) != null) {
            // Parse each line as a JSON object
            JSONObject jsonObject = new JSONObject(line);

            /**
             * { "model": "llama3.2", "created_at": "2023-08-04T08:52:19.385406455-07:00",
             * "message": { "role": "assistant", "content": "The", "images": null }, "done": false }
             */
            // Extract values from the JSON object
            String responseText = jsonObject.getJSONObject("message").getString("content");
            boolean done = jsonObject.getBoolean("done");
            streamOutput.append(responseText);

            // Display the parsed data
            System.out.println("Model: " + model);
            System.out.println("Response Text: " + responseText);
            System.out.println("Done: " + done);
            System.out.println("----------");

            // Break if response is marked as done
            if (done) {
              break;
            }
          }

          // reconstruct for further processing.
          responseJ = new JSONObject();
          // getJSONObject("message").getString("content");
          JSONObject message = new JSONObject();
          message.put("content", streamOutput.toString());
          responseJ.put("message", message);

        } else {

          while ((line = reader.readLine()) != null) {
            response.append(line);
          }
          String responseBody = response.toString();
          System.out.println("Response Body: " + responseBody);

          responseJ = new JSONObject(responseBody);
        }
      }

      // Close connection
      connection.disconnect();

    } catch (MalformedURLException ex) {
      logger.error("Malformed URL for Ollama API.", ex);
      java.util.logging.Logger.getLogger(BedrockBaseLM.class.getName()).log(Level.SEVERE, null, ex);
    } catch (IOException ex) {
      logger.error("IO Exception when calling Ollama API.", ex);
      java.util.logging.Logger.getLogger(BedrockBaseLM.class.getName()).log(Level.SEVERE, null, ex);
    } catch (Exception ex) {
      logger.error("An unexpected error occurred when calling Ollama API.", ex);
      java.util.logging.Logger.getLogger(BedrockBaseLM.class.getName()).log(Level.SEVERE, null, ex);
    }
    return responseJ;
  }

  /**
   * Streams the response from the Bedrock LLM API as JSON objects, emitting each line as it
   * arrives.
   *
   * @param model The model name.
   * @param messages The messages to send.
   * @param tools The tools to use.
   * @param stream If true, enables streaming mode.
   * @return Flowable emitting each response chunk as a JSONObject.
   */
  public Flowable<JSONObject> generateContent(
      String model, JSONArray messages, JSONArray tools, boolean stream) {
    return Flowable.create(
        emitter -> {
          try {
            String bearerToken = getBearerToken();
            if (bearerToken == null || bearerToken.isBlank()) {
              emitter.onError(
                  new IllegalStateException(
                      "Bedrock Bearer token not found. Set AWS_BEARER_TOKEN_BEDROCK, BEDROCK_BEARER_TOKEN, etc."));
              return;
            }
            String apiUrl = getBedrockBaseUrl(D_URL);
            JSONObject payload = new JSONObject();
            payload.put("messages", messages);
            if (tools != null) {
              payload.put("tools", tools);
            }
            String jsonString = payload.toString();
            URL url = new URL(apiUrl);
            HttpURLConnection connection = (HttpURLConnection) url.openConnection();
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            connection.setRequestProperty("Authorization", "Bearer " + bearerToken);
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(jsonString.getBytes("UTF-8").length);
            try (OutputStream outputStream = connection.getOutputStream();
                OutputStreamWriter writer = new OutputStreamWriter(outputStream, "UTF-8")) {
              writer.write(jsonString);
              writer.flush();
            }
            int responseCode = connection.getResponseCode();
            InputStream inputStream =
                (responseCode < 400) ? connection.getInputStream() : connection.getErrorStream();
            try (BufferedReader reader =
                new BufferedReader(new InputStreamReader(inputStream, "UTF-8"))) {
              String line;
              StringBuilder responseBuilder = new StringBuilder();
              while ((line = reader.readLine()) != null) {
                if (stream) {
                  try {
                    JSONObject chunk = new JSONObject(line);
                    emitter.onNext(chunk);
                  } catch (Exception e) {
                    responseBuilder.append(line);
                  }
                } else {
                  responseBuilder.append(line);
                }
              }
              if (!stream) {
                try {
                  JSONObject responseJ = new JSONObject(responseBuilder.toString());
                  emitter.onNext(responseJ);
                } catch (Exception e) {
                  emitter.onError(e);
                }
              }
              emitter.onComplete();
            }
          } catch (Exception ex) {
            emitter.onError(ex);
          }
        },
        io.reactivex.rxjava3.core.BackpressureStrategy.BUFFER);
  }

  private static void addCacheWriteMetadata(LlmResponse.Builder response, int cacheWriteTokens) {
    if (cacheWriteTokens > 0) {
      // CustomMetadata.numericValue is a float; strings preserve the exact integer count.
      response.customMetadata(
          ImmutableList.of(
              CustomMetadata.builder()
                  .key("bedrock.cacheWriteInputTokens")
                  .stringValue(Integer.toString(cacheWriteTokens))
                  .build()));
    }
  }

  // Add overloaded method for streaming token usage
  private GenerateContentResponseUsageMetadata getUsageMetadata(
      int promptTokens,
      int completionTokens,
      int totalTokens,
      int promptAudioTokens,
      int completionAudioTokens,
      int cachedPromptTokens) {
    if (totalTokens > 0 || promptTokens > 0 || completionTokens > 0 || cachedPromptTokens > 0) {
      logger.info(
          "Streaming token counts: prompt={}, cachedPrompt={}, completion={}, total={}",
          promptTokens,
          cachedPromptTokens,
          completionTokens,
          totalTokens);
      GenerateContentResponseUsageMetadata.Builder builder =
          GenerateContentResponseUsageMetadata.builder()
              .promptTokenCount(promptTokens)
              .candidatesTokenCount(completionTokens)
              .totalTokenCount(totalTokens > 0 ? totalTokens : promptTokens + completionTokens);

      if (cachedPromptTokens > 0) {
        builder.cachedContentTokenCount(cachedPromptTokens);
      }

      if (promptAudioTokens > 0) {
        builder.promptTokensDetails(
            ImmutableList.of(
                ModalityTokenCount.builder()
                    .modality(MediaModality.Known.AUDIO)
                    .tokenCount(promptAudioTokens)
                    .build()));
      }
      if (completionAudioTokens > 0) {
        builder.candidatesTokensDetails(
            ImmutableList.of(
                ModalityTokenCount.builder()
                    .modality(MediaModality.Known.AUDIO)
                    .tokenCount(completionAudioTokens)
                    .build()));
      }

      return builder.build();
    }
    return null;
  }

  /**
   * Returns the first positive-or-zero int found under any of the given keys (Bedrock Converse uses
   * camelCase; some payloads use snake_case or PascalCase).
   */
  private static int firstPresent(JSONObject obj, String... keys) {
    if (obj == null || keys == null) {
      return 0;
    }
    for (String key : keys) {
      if (key != null && obj.has(key) && !obj.isNull(key)) {
        return obj.optInt(key, 0);
      }
    }
    // Case-insensitive fallback for unexpected key casing
    Iterator<String> it = obj.keys();
    while (it.hasNext()) {
      String actual = it.next();
      for (String key : keys) {
        if (key != null && actual.equalsIgnoreCase(key) && !obj.isNull(actual)) {
          return obj.optInt(actual, 0);
        }
      }
    }
    return 0;
  }

  // Added private method for usage metadata extraction
  static GenerateContentResponseUsageMetadata getUsageMetadata(JSONObject agentResponse) {
    return Optional.ofNullable(agentResponse)
        .flatMap(
            response -> {
              Object usageObj = getKeyIgnoreCase(response, "usage", "Usage");
              if (usageObj instanceof JSONObject usage) {
                int promptTokens =
                    firstPresent(usage, "inputTokens", "input_tokens", "InputTokens");
                int completionTokens =
                    firstPresent(usage, "outputTokens", "output_tokens", "OutputTokens");
                int totalTokens = firstPresent(usage, "totalTokens", "total_tokens", "TotalTokens");
                int cachedPromptTokens =
                    firstPresent(
                        usage,
                        "cacheReadInputTokens",
                        "cache_read_input_tokens",
                        "CacheReadInputTokens");
                int cacheWriteTokens =
                    firstPresent(
                        usage,
                        "cacheWriteInputTokens",
                        "cache_write_input_tokens",
                        "CacheWriteInputTokens");

                // ADK counts cached input as part of the full prompt, just as Gemini does.
                promptTokens += cachedPromptTokens + cacheWriteTokens;

                if (totalTokens == 0 && (promptTokens > 0 || completionTokens > 0)) {
                  totalTokens = promptTokens + completionTokens;
                }

                if (totalTokens > 0
                    || promptTokens > 0
                    || completionTokens > 0
                    || cachedPromptTokens > 0) {
                  logger.info(
                      "Non-streaming token counts (Bedrock format): prompt={}, cachedPrompt={}, "
                          + "cacheWrite={}, completion={}, total={}",
                      promptTokens,
                      cachedPromptTokens,
                      cacheWriteTokens,
                      completionTokens,
                      totalTokens);
                  GenerateContentResponseUsageMetadata.Builder builder =
                      GenerateContentResponseUsageMetadata.builder()
                          .promptTokenCount(promptTokens)
                          .candidatesTokenCount(completionTokens)
                          .totalTokenCount(totalTokens);

                  if (cachedPromptTokens > 0) {
                    builder.cachedContentTokenCount(cachedPromptTokens);
                  }

                  if (usage.has("prompt_tokens_details")) {
                    JSONObject pDetails = usage.optJSONObject("prompt_tokens_details");
                    if (pDetails != null && pDetails.has("audio_tokens")) {
                      builder.promptTokensDetails(
                          ImmutableList.of(
                              ModalityTokenCount.builder()
                                  .modality(MediaModality.Known.AUDIO)
                                  .tokenCount(pDetails.getInt("audio_tokens"))
                                  .build()));
                    }
                  }
                  if (usage.has("completion_tokens_details")) {
                    JSONObject cDetails = usage.optJSONObject("completion_tokens_details");
                    if (cDetails != null && cDetails.has("audio_tokens")) {
                      builder.candidatesTokensDetails(
                          ImmutableList.of(
                              ModalityTokenCount.builder()
                                  .modality(MediaModality.Known.AUDIO)
                                  .tokenCount(cDetails.getInt("audio_tokens"))
                                  .build()));
                    }
                  }

                  return Optional.of(builder.build());
                }
              }
              return Optional.empty();
            })
        .orElse(null);
  }

  public static void main(String[] args) {
    String modelId = "openai.gpt-oss-120b-1:0";
    String bedrockBaseUrl = "https://bedrock-runtime.us-west-2.amazonaws.com/model";
    BedrockBaseLM ollamaLlm = new BedrockBaseLM(modelId, bedrockBaseUrl);

    JSONArray systemArray = buildSystemArray("You are a helpful assistant.");
    JSONArray userOnlyMessages = new JSONArray();
    userOnlyMessages.put(
        new JSONObject()
            .put("role", "user")
            .put(
                "content",
                new JSONArray().put(new JSONObject().put("text", "Say hello in one word."))));

    // --- Test Streaming Call ---
    System.out.println("--- Testing Streaming API Call ---");
    try {
      System.out.println("Attempting to call Ollama API (Streaming)...");
      System.out.println("Using model ID: " + modelId);
      System.out.println("Fetching Ollama endpoint from environment variable: " + BEDROCK_ENV_VAR);

      BufferedReader responseReader =
          ollamaLlm.callLLMChatStream(modelId, systemArray, userOnlyMessages, null);

      if (responseReader != null) {
        System.out.println("\nAPI Call Successful! Streaming response:");
        String line;
        int rawLineCount = 0;
        int partCount = 0;
        boolean foundDone = false;
        while ((line = responseReader.readLine()) != null) {
          rawLineCount++;
          boolean isJson = false;
          try {
            JSONObject chunk = new JSONObject(line);
            isJson = true;
            if (chunk.optBoolean("done", false)) {
              foundDone = true;
              break;
            }
            if (chunk.has("output")) {
              JSONObject output = chunk.getJSONObject("output");
              if (output.has("message")) {
                JSONObject message = output.getJSONObject("message");
                if (message.has("content")) {
                  JSONArray contentArr = message.getJSONArray("content");
                  for (int i = 0; i < contentArr.length(); i++) {
                    partCount++;
                    JSONObject contentObj = contentArr.getJSONObject(i);
                    // Print the full JSON structure of each part
                    if (contentObj.has("text")) {
                      System.out.print(contentObj.getString("text"));
                    }
                    if (contentObj.has("part")) {
                      System.out.print(" [part: " + contentObj.getString("part") + "]");
                    }
                  }
                }
              }
            }
          } catch (Exception e) {
            System.out.println("[Line " + rawLineCount + "] Raw: " + line);
          }
        }
        System.out.println(); // Print newline at end
        System.out.println("Total raw lines received: " + rawLineCount);
        System.out.println("Total parts processed: " + partCount);
      } else {
        System.err.println("Streaming API Call failed. Check logs for details.");
      }

    } catch (RuntimeException e) {
      System.err.println("Error during Streaming API call (Runtime): " + e.getMessage());
      System.err.println(
          "Please ensure the environment variable '" + BEDROCK_ENV_VAR + "' is set correctly.");
      e.printStackTrace();
    } catch (Exception e) {
      System.err.println(
          "An unexpected error occurred during Streaming API call: " + e.getMessage());
      e.printStackTrace();
    }

    System.out.println("\n\n--- Testing Non-Streaming API Call ---");
    // --- Test Non-Streaming Call ---
    try {
      System.out.println("Attempting to call Ollama API (Non-Streaming)...");
      System.out.println("Using model ID: " + modelId);

      JSONObject responseJson = ollamaLlm.callLLMChat(modelId, systemArray, userOnlyMessages, null);

      if (responseJson != null && !responseJson.isEmpty()) {
        System.out.println("\nAPI Call Successful! Non-Streaming response:");
        System.out.println(responseJson.toString(4)); // Pretty print JSON
      } else {
        System.err.println("Non-Streaming API Call failed. Check logs for details.");
      }

    } catch (RuntimeException e) {
      System.err.println("Error during Non-Streaming API call (Runtime): " + e.getMessage());
      e.printStackTrace();
    } catch (Exception e) {
      System.err.println(
          "An unexpected error occurred during Non-Streaming API call: " + e.getMessage());
      e.printStackTrace();
    }
  }
}
