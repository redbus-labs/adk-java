package com.google.adk.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.adk.attachments.adk.ArtifactLoadContext;
import com.google.adk.attachments.adk.ArtifactLoadContextProvider;
import com.google.adk.models.LlmRequest;
import com.google.adk.sessions.State;
import com.google.genai.types.Part;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.Single;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class LoadArtifactsToolPolicyTest {

  @Test
  void rejectsModelRequestedNamesOutsideTheTrustedAllowList() {
    ToolContext toolContext = mock(ToolContext.class);
    ArtifactLoadContextProvider provider =
        ignored ->
            new ArtifactLoadContext(
                "APP",
                "CLIENT",
                "SESSION",
                "SET",
                Set.of("invoice.pdf"),
                Set.of(),
                Set.of("application/pdf"),
                true,
                "loaded");
    LoadArtifactsTool tool = new LoadArtifactsTool(provider);

    Map<String, Object> response =
        tool.runAsync(Map.of("artifact_names", List.of("other.pdf")), toolContext).blockingGet();

    @SuppressWarnings("unchecked")
    List<Map<String, Object>> results = (List<Map<String, Object>>) response.get("results");
    assertEquals(LoadArtifactsTool.STATUS_POLICY_VIOLATION, results.get(0).get("status"));
    verify(toolContext, never()).loadArtifact(eq("other.pdf"));
  }

  @Test
  void skipsReloadWhenApplicationPolicyDisallowsIt() {
    ToolContext toolContext = mock(ToolContext.class);
    ArtifactLoadContextProvider provider =
        ignored ->
            new ArtifactLoadContext(
                "APP",
                "CLIENT",
                "SESSION",
                "SET",
                Set.of("invoice.pdf"),
                Set.of(),
                Set.of("application/pdf"),
                false,
                "loaded");
    LoadArtifactsTool tool = new LoadArtifactsTool(provider);

    Map<String, Object> response =
        tool.runAsync(Map.of("artifact_names", List.of("invoice.pdf")), toolContext).blockingGet();

    @SuppressWarnings("unchecked")
    List<Map<String, Object>> results = (List<Map<String, Object>>) response.get("results");
    assertEquals(LoadArtifactsTool.STATUS_LOAD_SKIPPED, results.get(0).get("status"));
    verify(toolContext, never()).loadArtifact(eq("invoice.pdf"));
  }

  @Test
  void preloadsOnlyTrustedNamesAndMarksCompletionAfterSuccess() {
    ToolContext toolContext = mock(ToolContext.class);
    ArtifactLoadContextProvider provider =
        ignored ->
            new ArtifactLoadContext(
                "APP",
                "CLIENT",
                "SESSION",
                "SET",
                Set.of("invoice.pdf"),
                Set.of("invoice.pdf"),
                Set.of("application/pdf"),
                true,
                "attachmentArtifactsLoaded");
    when(toolContext.listArtifacts()).thenReturn(Single.just(List.of("invoice.pdf")));
    when(toolContext.loadArtifact(eq("invoice.pdf")))
        .thenReturn(Maybe.just(Part.fromText("trusted artifact")));
    State state = new State(new java.util.HashMap<>());
    when(toolContext.state()).thenReturn(state);

    LlmRequest.Builder request = LlmRequest.builder().model("test-model");
    new LoadArtifactsTool(provider).processLlmRequest(request, toolContext).blockingAwait();

    assertEquals("true", state.get("attachmentArtifactsLoaded"));
    assertTrue(
        request.build().contents().stream()
            .flatMap(content -> content.parts().orElse(List.of()).stream())
            .anyMatch(part -> part.text().orElse("").contains("trusted artifact")));
    verify(toolContext).loadArtifact(eq("invoice.pdf"));
  }
}
