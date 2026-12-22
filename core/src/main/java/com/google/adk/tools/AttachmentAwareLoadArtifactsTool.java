package com.google.adk.tools;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.google.adk.JsonBaseModel;
import com.google.adk.attachments.adk.ArtifactLoadContext;
import com.google.adk.attachments.adk.ArtifactLoadContextProvider;
import com.google.adk.models.LlmRequest;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.genai.types.Blob;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.Part;
import com.google.genai.types.Schema;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Observable;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.Single;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Generic ADK load-only tool for applications that store user files as ADK artifacts.
 *
 * <p>The tool loads Parts into the current request but does not perform multimodal analysis. The
 * application supplies trusted scope and policy through {@link ArtifactLoadContextProvider}; the
 * model can supply artifact names but cannot select an app, client or session scope.
 */
final class AttachmentAwareLoadArtifactsTool extends BaseTool {
  public static final String STATUS_SUCCESS = "SUCCESS";
  public static final String STATUS_NOT_FOUND = "NOT_FOUND";
  public static final String STATUS_LOAD_FAILED = "LOAD_FAILED";
  public static final String STATUS_UNSUPPORTED_FORMAT = "UNSUPPORTED_FORMAT";
  public static final String STATUS_LOAD_SKIPPED = "LOAD_SKIPPED";
  public static final String STATUS_POLICY_VIOLATION = "POLICY_VIOLATION";

  private static final Logger logger =
      LoggerFactory.getLogger(AttachmentAwareLoadArtifactsTool.class);
  private static final Set<String> DEFAULT_MIME_TYPES =
      Set.of("image/jpeg", "image/png", "image/webp", "application/pdf");

  private final ArtifactLoadContextProvider contextProvider;
  private final String policyInstructions;

  AttachmentAwareLoadArtifactsTool(ArtifactLoadContextProvider contextProvider) {
    this(
        contextProvider,
        "Call load_artifacts only when the current application policy "
            + "requires the file bytes. Do not invent details when loading fails.");
  }

  AttachmentAwareLoadArtifactsTool(
      ArtifactLoadContextProvider contextProvider, String policyInstructions) {
    super(
        "load_artifacts",
        "Loads stored artifacts into the current request so the parent model can analyze "
            + "them. Load-only; it does not call another model.");
    this.contextProvider = contextProvider;
    this.policyInstructions = policyInstructions == null ? "" : policyInstructions;
  }

  @Override
  public Optional<FunctionDeclaration> declaration() {
    return Optional.of(
        FunctionDeclaration.builder()
            .name(name())
            .description(description())
            .parameters(
                Schema.builder()
                    .type("OBJECT")
                    .properties(
                        ImmutableMap.of(
                            "artifact_names",
                            Schema.builder()
                                .type("ARRAY")
                                .items(Schema.builder().type("STRING").build())
                                .build()))
                    .build())
            .build());
  }

  @Override
  public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
    ArtifactLoadContext context = resolveContext(toolContext);
    List<String> requested = requestedNames(args);
    List<Map<String, Object>> results = new ArrayList<>();
    List<String> successfulNames = new ArrayList<>();

    for (String rawName : requested) {
      if (rawName == null || rawName.isBlank()) continue;
      String artifactName = rawName.trim();
      if (!context.allowReload()) {
        results.add(
            result(
                artifactName,
                STATUS_LOAD_SKIPPED,
                "Artifact loading is not permitted by the application policy"));
        continue;
      }
      if (!context.permits(artifactName)) {
        results.add(
            result(
                artifactName,
                STATUS_POLICY_VIOLATION,
                "Artifact is outside the application policy scope"));
        continue;
      }
      Map<String, Object> outcome = loadOne(artifactName, toolContext, context);
      results.add(outcome);
      if (STATUS_SUCCESS.equals(outcome.get("status"))) successfulNames.add(artifactName);
    }

    Map<String, Object> response = new LinkedHashMap<>();
    response.put("artifact_names", successfulNames);
    response.put("results", results);
    return Single.just(response);
  }

  @Override
  public Completable processLlmRequest(
      LlmRequest.Builder llmRequestBuilder, ToolContext toolContext) {
    return super.processLlmRequest(llmRequestBuilder, toolContext)
        .andThen(preloadArtifacts(llmRequestBuilder, toolContext))
        .andThen(appendArtifactCatalogInstructions(llmRequestBuilder, toolContext))
        .andThen(processLoadFunctionCall(llmRequestBuilder, toolContext));
  }

  /**
   * Loads application-selected artifacts before the model sees the request. The application decides
   * the names and timing through the trusted context provider; the model cannot request this path
   * by changing tool arguments.
   */
  private Completable preloadArtifacts(LlmRequest.Builder requestBuilder, ToolContext toolContext) {
    ArtifactLoadContext context = resolveContext(toolContext);
    if (!context.shouldPreload()) return Completable.complete();

    return Observable.fromIterable(context.preloadArtifactNames())
        .flatMapCompletable(
            artifactName -> {
              if (!context.permits(artifactName)) {
                return Completable.error(
                    new IllegalStateException(
                        "Preload artifact is outside the trusted scope: " + artifactName));
              }
              return loadScopedArtifact(toolContext, context, artifactName)
                  .switchIfEmpty(
                      Single.error(
                          new IllegalStateException("Artifact not found: " + artifactName)))
                  .flatMapCompletable(
                      part ->
                          Completable.fromAction(
                              () ->
                                  appendPart(
                                      requestBuilder, "Artifact " + artifactName + " is:", part)));
            })
        .andThen(
            Completable.fromAction(
                () -> {
                  if (!context.preloadCompletionStateKey().isBlank()) {
                    toolContext.state().put(context.preloadCompletionStateKey(), "true");
                  }
                  requestBuilder.appendInstructions(
                      ImmutableList.of(
                          "The application preloaded the current attachment artifact(s) into "
                              + "this request. Analyze them directly; do not call "
                              + "load_artifacts again for the same artifacts unless a fresh "
                              + "reread is explicitly required."));
                }));
  }

  private Completable appendArtifactCatalogInstructions(
      LlmRequest.Builder requestBuilder, ToolContext toolContext) {
    return Single.just(resolveContext(toolContext).allowedArtifactNames().stream().sorted().toList())
        .flatMapCompletable(
            names -> {
              if (names.isEmpty()) return Completable.complete();
              try {
                String instructions =
                    "You have a list of artifacts:\n  "
                        + JsonBaseModel.getMapper().writeValueAsString(names)
                        + "\n\n"
                        + policyInstructions;
                requestBuilder.appendInstructions(ImmutableList.of(instructions));
                return Completable.complete();
              } catch (JsonProcessingException e) {
                return Completable.error(e);
              }
            });
  }

  private Completable processLoadFunctionCall(
      LlmRequest.Builder requestBuilder, ToolContext toolContext) {
    if (!resolveContext(toolContext).allowReload()) return Completable.complete();
    LlmRequest request = requestBuilder.build();
    if (request.contents().isEmpty()) return Completable.complete();
    return request
        .contents()
        .get(request.contents().size() - 1)
        .parts()
        .filter(parts -> !parts.isEmpty())
        .flatMap(parts -> parts.get(0).functionResponse())
        .filter(response -> Objects.equals(response.name().orElse(null), name()))
        .flatMap(FunctionResponse::response)
        .flatMap(map -> Optional.ofNullable(map.get("artifact_names")))
        .filter(value -> value instanceof List)
        .map(value -> (List<?>) value)
        .filter(names -> !names.isEmpty())
        .map(
            names ->
                Observable.fromIterable(names)
                    .filter(Objects::nonNull)
                    .map(Object::toString)
                    .flatMapCompletable(name -> appendArtifact(requestBuilder, toolContext, name)))
        .orElse(Completable.complete());
  }

  private Completable appendArtifact(
      LlmRequest.Builder requestBuilder, ToolContext toolContext, String artifactName) {
    ArtifactLoadContext context = resolveContext(toolContext);
    if (!context.permits(artifactName)) return Completable.complete();
    return loadScopedArtifact(toolContext, context, artifactName)
        .flatMapCompletable(
            part ->
                Completable.fromAction(
                    () -> appendPart(requestBuilder, "Artifact " + artifactName + " is:", part)))
        .onErrorComplete(
            error -> {
              logger.warn("Unable to inject artifact '{}': {}", artifactName, error.getMessage());
              return true;
            });
  }

  private static void appendPart(LlmRequest.Builder builder, String prefix, Part part) {
    builder.contents(
        ImmutableList.<Content>builder()
            .addAll(builder.build().contents())
            .add(Content.fromParts(Part.fromText(prefix), part))
            .build());
  }

  private Map<String, Object> loadOne(
      String artifactName, ToolContext toolContext, ArtifactLoadContext context) {
    Set<String> allowedMimeTypes = context.allowedMimeTypes().isEmpty()
        ? DEFAULT_MIME_TYPES : context.allowedMimeTypes();
    if (toolContext == null) {
      return result(artifactName, STATUS_LOAD_FAILED, "Unable to read artifact bytes");
    }
    try {
      Part part = loadScopedArtifact(toolContext, context, artifactName).blockingGet();
      if (part == null)
        return result(artifactName, STATUS_NOT_FOUND, "Artifact not found in store");
      Optional<Blob> inlineData = part.inlineData();
      Optional<byte[]> bytes = inlineData.flatMap(Blob::data);
      if (inlineData.isEmpty() || bytes.isEmpty() || bytes.get().length == 0) {
        return result(artifactName, STATUS_UNSUPPORTED_FORMAT, "File format unreadable");
      }
      Optional<String> mime = inlineData.get().mimeType();
      if (mime.isPresent()
          && !allowedMimeTypes.isEmpty()
          && !allowedMimeTypes.contains(mime.get())) {
        Map<String, Object> result =
            result(artifactName, STATUS_UNSUPPORTED_FORMAT, "File format unreadable");
        result.put("mime_type", mime.get());
        return result;
      }
      Map<String, Object> result =
          result(artifactName, STATUS_SUCCESS, "Artifact loaded for parent model analysis");
      mime.ifPresent(value -> result.put("mime_type", value));
      return result;
    } catch (Exception e) {
      logger.warn("Unable to load artifact '{}': {}", artifactName, e.getMessage());
      return result(artifactName, STATUS_LOAD_FAILED, "Unable to read artifact bytes");
    }
  }

  private Maybe<Part> loadScopedArtifact(
      ToolContext toolContext, ArtifactLoadContext context, String artifactName) {
    if (toolContext == null || context.artifactOwnerId() == null
        || context.artifactOwnerId().isBlank() || !context.permits(artifactName)) {
      return Maybe.error(new IllegalStateException("Invalid trusted attachment scope"));
    }
    var invocation = toolContext.invocationContext();
    if (invocation == null || invocation.artifactService() == null || invocation.session() == null
        || !Objects.equals(context.appName(), invocation.appName())
        || !Objects.equals(context.sessionId(), invocation.session().id())
        || context.appName() == null || context.appName().isBlank()
        || context.sessionId() == null || context.sessionId().isBlank()) {
      return Maybe.error(new IllegalStateException("Attachment scope does not match invocation"));
    }
    return invocation.artifactService().loadArtifact(
        context.appName(), context.artifactOwnerId(), context.sessionId(), artifactName);
  }

  private ArtifactLoadContext resolveContext(ToolContext toolContext) {
    if (contextProvider == null) {
      return new ArtifactLoadContext(null, null, null, null, Set.of(), DEFAULT_MIME_TYPES, false);
    }
    ArtifactLoadContext context = contextProvider.resolve(toolContext);
    if (context == null) {
      throw new IllegalStateException("ArtifactLoadContextProvider returned null");
    }
    return context;
  }

  private static List<String> requestedNames(Map<String, Object> args) {
    if (args == null || !(args.get("artifact_names") instanceof List<?> raw)) {
      return List.of();
    }
    return raw.stream().map(value -> value == null ? null : value.toString()).toList();
  }

  private static Map<String, Object> result(String artifactName, String status, String message) {
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("artifact_name", artifactName);
    result.put("status", status);
    result.put("message", message);
    return result;
  }
}
