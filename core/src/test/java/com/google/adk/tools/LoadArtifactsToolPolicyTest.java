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
import com.google.adk.agents.InvocationContext;
import com.google.adk.artifacts.InMemoryArtifactService;
import com.google.adk.sessions.Session;
import com.google.adk.models.LlmRequest;
import com.google.adk.sessions.State;
import com.google.genai.types.Part;
import com.google.genai.types.Content;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.Single;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class LoadArtifactsToolPolicyTest {

  @Test
  void preloadsUsingVerifiedOwnerInsteadOfInvocationUser() {
    InMemoryArtifactService store = new InMemoryArtifactService();
    store.saveArtifact("APP", "29686826", "SESSION", "invoice.pdf",
        Part.fromBytes(new byte[] {1, 2, 3}, "application/pdf")).blockingGet();
    ToolContext toolContext = mock(ToolContext.class);
    InvocationContext invocation = mock(InvocationContext.class);
    Session session = mock(Session.class);
    when(toolContext.invocationContext()).thenReturn(invocation);
    when(invocation.artifactService()).thenReturn(store);
    when(invocation.appName()).thenReturn("APP");
    when(invocation.session()).thenReturn(session);
    when(session.id()).thenReturn("SESSION");
    when(invocation.userId()).thenReturn("mri-client");
    when(toolContext.state()).thenReturn(new State(new java.util.HashMap<>()));
    when(toolContext.listArtifacts()).thenReturn(Single.just(List.of()));
    when(toolContext.loadArtifact(eq("invoice.pdf"))).thenReturn(Maybe.empty());
    ArtifactLoadContextProvider provider = ignored -> new ArtifactLoadContext(
        "APP", "29686826", "SESSION", "SET", Set.of("invoice.pdf"),
        Set.of("invoice.pdf"), Set.of("application/pdf"), true, "loaded");
    LlmRequest.Builder request = LlmRequest.builder().model("test-model");
    new LoadArtifactsTool(provider).processLlmRequest(request, toolContext).blockingAwait();
    assertEquals("true", toolContext.state().get("loaded"));
    assertTrue(request.build().contents().stream()
        .flatMap(content -> content.parts().orElse(List.of()).stream())
        .anyMatch(part -> part.inlineData().isPresent()));
  }

  @Test
  void modelRequestedLoadUsesVerifiedOwnerAndRejectsInvalidScope() {
    InMemoryArtifactService store = new InMemoryArtifactService();
    store.saveArtifact("APP", "29686826", "SESSION", "invoice.pdf",
        Part.fromBytes(new byte[] {1, 2, 3}, "application/pdf")).blockingGet();
    ToolContext context = mock(ToolContext.class);
    InvocationContext invocation = mock(InvocationContext.class);
    Session session = mock(Session.class);
    when(context.invocationContext()).thenReturn(invocation);
    when(invocation.artifactService()).thenReturn(store);
    when(invocation.appName()).thenReturn("APP");
    when(invocation.session()).thenReturn(session);
    when(session.id()).thenReturn("SESSION");
    when(invocation.userId()).thenReturn("mri-client");
    for (String[] scope : new String[][] {
        {"APP", "29686826", "SESSION", "SUCCESS"},
        {"APP", "", "SESSION", "LOAD_FAILED"},
        {"OTHER", "29686826", "SESSION", "LOAD_FAILED"},
        {"APP", "29686826", "OTHER", "LOAD_FAILED"}}) {
      var tool = new LoadArtifactsTool(ignored -> new ArtifactLoadContext(
          scope[0], scope[1], scope[2], "SET", Set.of("invoice.pdf"),
          Set.of("application/pdf"), true));
      Map<String, Object> response = tool.runAsync(
          Map.of("artifact_names", List.of("invoice.pdf")), context).blockingGet();
      @SuppressWarnings("unchecked")
      List<Map<String, Object>> results = (List<Map<String, Object>>) response.get("results");
      assertEquals(scope[3], results.get(0).get("status"));
    }
    var tool = new LoadArtifactsTool(ignored -> new ArtifactLoadContext(
        "APP", "29686826", "SESSION", "SET", Set.of("invoice.pdf"),
        Set.of("application/pdf"), true));
    LlmRequest.Builder request = LlmRequest.builder().model("test-model").contents(List.of(
        Content.fromParts(Part.fromFunctionResponse("load_artifacts",
            Map.of("artifact_names", List.of("invoice.pdf", "unapproved.pdf"))))));
    tool.processLlmRequest(request, context).blockingAwait();
    assertTrue(request.build().contents().stream()
        .flatMap(content -> content.parts().orElse(List.of()).stream())
        .anyMatch(part -> part.inlineData().isPresent()));
    verify(context, never()).listArtifacts();
    verify(context, never()).loadArtifact(eq("unapproved.pdf"));
  }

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
    InvocationContext invocation = mock(InvocationContext.class);
    Session session = mock(Session.class);
    InMemoryArtifactService store = new InMemoryArtifactService();
    store.saveArtifact("APP", "CLIENT", "SESSION", "invoice.pdf", Part.fromText("trusted artifact")).blockingGet();
    when(toolContext.invocationContext()).thenReturn(invocation);
    when(invocation.artifactService()).thenReturn(store);
    when(invocation.appName()).thenReturn("APP");
    when(invocation.session()).thenReturn(session);
    when(session.id()).thenReturn("SESSION");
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
    State state = new State(new java.util.HashMap<>());
    when(toolContext.state()).thenReturn(state);

    LlmRequest.Builder request = LlmRequest.builder().model("test-model");
    new LoadArtifactsTool(provider).processLlmRequest(request, toolContext).blockingAwait();

    assertEquals("true", state.get("attachmentArtifactsLoaded"));
    assertTrue(
        request.build().contents().stream()
            .flatMap(content -> content.parts().orElse(List.of()).stream())
            .anyMatch(part -> part.text().orElse("").contains("trusted artifact")));
    verify(toolContext, never()).loadArtifact(eq("invoice.pdf"));
  }
}
