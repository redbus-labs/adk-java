/*
 * Copyright 2025 Google LLC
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

package com.google.adk.models.failover;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.adk.agents.Instruction;
import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.LlmAgent;
import com.google.adk.models.BaseLlm;
import com.google.adk.models.BaseLlmConnection;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.adk.models.errors.LlmHttpException;
import com.google.adk.sessions.InMemorySessionService;
import com.google.adk.sessions.Session;
import com.google.genai.types.Content;
import com.google.genai.types.Part;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Single;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class FailoverModelExperimentTest {
  @Test
  void replacesOnlyAgentInstructionOnEachAttemptAndLeavesOriginalIntact() {
    List<LlmRequest> requests = new ArrayList<>();
    FailoverLlm llm =
        FailoverLlm.builder()
            .primary(entry("primary", "Primary instructions", true, requests))
            .fallback(entry("fallback", "Fallback instructions", false, requests))
            .build();
    LlmRequest request = request();
    llm.generateContent(request, false).blockingFirst();
    assertThat(requests).hasSize(2);
    assertThat(requests.get(0).getFirstSystemInstruction().orElseThrow())
        .isEqualTo("Global rules\n\nPrimary instructions\n\nTool guidance");
    assertThat(requests.get(1).getFirstSystemInstruction().orElseThrow())
        .isEqualTo("Global rules\n\nFallback instructions\n\nTool guidance");
    assertThat(request.getFirstSystemInstruction().orElseThrow())
        .isEqualTo("Global rules\n\nDefault instructions\n\nTool guidance");
    assertThat(
            requests
                .get(1)
                .liveConnectConfig()
                .systemInstruction()
                .orElseThrow()
                .parts()
                .orElseThrow()
                .get(0)
                .text()
                .orElseThrow())
        .isEqualTo(requests.get(1).getFirstSystemInstruction().orElseThrow());
    assertThat(requests.get(1).model()).hasValue("fallback");
  }

  @Test
  void entriesWithoutOverrideKeepTheDefaultInstruction() {
    List<LlmRequest> requests = new ArrayList<>();
    BaseLlm model = model("primary", false, requests);
    FailoverLlm.builder().primary(model).build().generateContent(request(), false).blockingFirst();
    assertThat(requests.get(0).getFirstSystemInstruction())
        .isEqualTo(request().getFirstSystemInstruction());
  }

  @Test
  void resolvesSessionStateAndDynamicInstructions() {
    FailoverModel entry =
        FailoverModel.builder()
            .model(model("primary", false, new ArrayList<>()))
            .instruction("Hello {city}")
            .build();
    assertThat(
            entry
                .prepare(request(), context("s", "a"))
                .blockingGet()
                .getFirstSystemInstruction()
                .orElseThrow())
        .contains("Hello Bengaluru");
    FailoverModel dynamic =
        FailoverModel.builder()
            .model(model("dynamic", false, new ArrayList<>()))
            .instruction(new Instruction.Provider(ctx -> Single.just("Dynamic {city}")))
            .build();
    assertThat(
            dynamic
                .prepare(request(), context("s", "a"))
                .blockingGet()
                .getFirstSystemInstruction()
                .orElseThrow())
        .contains("Dynamic {city}");
    assertThrows(
        IllegalArgumentException.class, () -> dynamic.prepare(request(), null).blockingGet());
  }

  @Test
  void supplierIsMemoizedIncludingPrimaryNameLookup() {
    AtomicInteger builds = new AtomicInteger();
    FailoverModel entry =
        FailoverModel.builder()
            .modelSupplier(
                () -> {
                  builds.incrementAndGet();
                  return model("primary", false, new ArrayList<>());
                })
            .build();
    FailoverLlm llm = FailoverLlm.builder().primary(entry).build();
    llm.generateContent(request(), false).blockingFirst();
    llm.generateContent(request(), false).blockingFirst();
    assertThat(builds.get()).isEqualTo(1);
  }

  @Test
  void applicationSelectionExecutesOnlyItsChosenChainAndFallback() {
    for (FailoverLlm.Chain selection : FailoverLlm.Chain.values()) {
      List<LlmRequest> requests = new ArrayList<>();
      FailoverLlm llm = chains("A", requests);
      llm.generateContent(request(), false, context("s", "a"), selection).blockingFirst();
      String prefix = selection == FailoverLlm.Chain.EXPERIMENT ? "experiment" : "control";
      assertThat(requests.stream().map(r -> r.model().orElseThrow()).toList())
          .containsExactly(prefix + "-primary", prefix + "-fallback")
          .inOrder();
      assertThat(requests.get(1).getFirstSystemInstruction().orElseThrow())
          .contains(prefix + " fallback");
    }
  }

  @Test
  void experimentFailureNeverCallsControlAndPinnedFallbackKeepsItsInstruction() {
    List<LlmRequest> requests = new ArrayList<>();
    FailoverLlm llm = chains("A", requests);
    InvocationContext context = context("sticky", "A");
    llm.generateContent(request(), false, context, FailoverLlm.Chain.EXPERIMENT)
        .toList()
        .blockingGet();
    llm.generateContent(request(), false, context, FailoverLlm.Chain.EXPERIMENT)
        .toList()
        .blockingGet();
    assertThat(requests.stream().map(r -> r.model().orElseThrow()).toList())
        .containsExactly("experiment-primary", "experiment-fallback", "experiment-fallback")
        .inOrder();
  }

  @Test
  void rejectsOverwrittenInstruction() {
    LlmRequest request = request();
    LlmRequest changed =
        request.toBuilder()
            .config(
                request.config().orElseThrow().toBuilder()
                    .systemInstruction(Content.fromParts(Part.fromText("Overwritten")))
                    .build())
            .build();
    assertThrows(
        IllegalStateException.class,
        () ->
            entry("primary", "new", false, new ArrayList<>()).prepare(changed, null).blockingGet());
  }

  @Test
  void controlTrafficDoesNotConstructExperimentClients() {
    AtomicInteger builds = new AtomicInteger();
    FailoverModel experiment =
        FailoverModel.builder()
            .modelSupplier(
                () -> {
                  builds.incrementAndGet();
                  return model("experiment", false, new ArrayList<>());
                })
            .instruction("experiment")
            .build();
    FailoverLlm llm =
        FailoverLlm.fromChains(
            List.of(entry("control", "control", false, new ArrayList<>())),
            List.of(experiment),
            FailoverConfig.defaults(),
            "A",
            "v1",
            "v2");
    llm.generateContent(request(), false, context("lazy", "A")).toList().blockingGet();
    assertThat(builds.get()).isEqualTo(0);
  }

  @Test
  void variantsCannotShareFallbackOffsetsEvenWhenCallerSuppliesIdenticalChainIds() {
    List<LlmRequest> requests = new ArrayList<>();
    FailoverConfig shared = FailoverConfig.defaults();
    List<FailoverModel> control =
        List.of(
            entry("control-primary", "control primary", true, requests),
            entry("control-fallback", "control fallback", false, requests));
    List<FailoverModel> experiment =
        List.of(
            entry("experiment-primary", "experiment primary", false, requests),
            entry("experiment-fallback", "experiment fallback", false, requests));
    InvocationContext context = context("same-session", "A");
    FailoverLlm.fromChains(control, experiment, shared, "A", "same-id", "same-id")
        .generateContent(request(), false, context)
        .toList()
        .blockingGet();
    FailoverLlm.fromChains(control, experiment, shared, "A", "same-id", "same-id")
        .generateContent(request(), false, context, FailoverLlm.Chain.EXPERIMENT)
        .toList()
        .blockingGet();
    assertThat(requests.get(requests.size() - 1).model()).hasValue("experiment-primary");
  }

  @Test
  void concurrentApplicationSelectionsUseIndependentListsOnTheSameInstance() {
    List<LlmRequest> requests = java.util.Collections.synchronizedList(new ArrayList<>());
    FailoverLlm llm = chains("A", requests);
    Flowable.merge(
            llm.generateContent(request(), false, null, FailoverLlm.Chain.CONTROL)
                .subscribeOn(io.reactivex.rxjava3.schedulers.Schedulers.computation()),
            llm.generateContent(request(), false, null, FailoverLlm.Chain.EXPERIMENT)
                .subscribeOn(io.reactivex.rxjava3.schedulers.Schedulers.computation()))
        .toList()
        .blockingGet();
    assertThat(requests.stream().map(r -> r.model().orElseThrow()).toList())
        .containsExactly(
            "control-primary", "control-fallback", "experiment-primary", "experiment-fallback");
    for (LlmRequest request : requests) {
      String expected = request.model().orElseThrow().replace('-', ' ');
      assertThat(request.getFirstSystemInstruction().orElseThrow()).contains(expected);
    }
  }

  @Test
  void explicitExperimentSelectionWithoutAnExperimentReturnsAnError() {
    FailoverLlm llm =
        FailoverLlm.builder().primary(model("primary", false, new ArrayList<>())).build();
    assertThrows(
        IllegalStateException.class,
        () ->
            llm.generateContent(request(), false, null, FailoverLlm.Chain.EXPERIMENT)
                .blockingFirst());
  }

  @Test
  void failedAttemptHookReportsPrimaryAndDoesNotWriteApplicationState() {
    List<Integer> failures = new ArrayList<>();
    FailoverLlm llm =
        new FailoverLlm(
            List.of(
                entry("primary", "primary", true, new ArrayList<>()),
                entry("fallback", "fallback", false, new ArrayList<>())),
            List.of(),
            FailoverConfig.defaults(),
            "A",
            "chain",
            null) {
          @Override
          protected io.reactivex.rxjava3.core.Completable onAttemptFailure(
              InvocationContext context, int index) {
            failures.add(index);
            return io.reactivex.rxjava3.core.Completable.complete();
          }
        };
    InvocationContext context = context("hook", "A");
    llm.generateContent(request(), false, context).toList().blockingGet();
    assertThat(failures).containsExactly(0);
    assertThat(context.session().state()).containsExactly("city", "Bengaluru");
    assertThat(context.session().events()).isEmpty();
  }

  @Test
  void hookFailureDoesNotPreventFallback() {
    List<LlmRequest> requests = new ArrayList<>();
    FailoverLlm llm =
        new FailoverLlm(
            List.of(
                entry("primary", "primary", true, requests),
                entry("fallback", "fallback", false, requests)),
            List.of(),
            FailoverConfig.defaults(),
            "A",
            "chain",
            null) {
          @Override
          protected io.reactivex.rxjava3.core.Completable onAttemptFailure(
              InvocationContext context, int index) {
            throw new IllegalStateException("telemetry unavailable");
          }
        };
    llm.generateContent(request(), false)
        .test()
        .assertComplete()
        .assertNoErrors()
        .assertValueCount(1);
    assertThat(requests).hasSize(2);
  }

  private static FailoverLlm chains(String name, List<LlmRequest> requests) {
    return FailoverLlm.fromChains(
        List.of(
            entry("control-primary", "control primary", true, requests),
            entry("control-fallback", "control fallback", false, requests)),
        List.of(
            entry("experiment-primary", "experiment primary", true, requests),
            entry("experiment-fallback", "experiment fallback", false, requests)),
        FailoverConfig.defaults(),
        name,
        "v1",
        "v2");
  }

  private static LlmRequest request() {
    return LlmRequest.builder()
        .appendInstructions(List.of("Global rules"))
        .appendAgentInstruction("Default instructions")
        .appendInstructions(List.of("Tool guidance"))
        .build();
  }

  private static FailoverModel entry(
      String name, String instruction, boolean fail, List<LlmRequest> requests) {
    return FailoverModel.builder()
        .model(model(name, fail, requests))
        .instruction(instruction)
        .build();
  }

  private static BaseLlm model(String name, boolean fail, List<LlmRequest> requests) {
    return new BaseLlm(name) {
      @Override
      public Flowable<LlmResponse> generateContent(LlmRequest request, boolean stream) {
        requests.add(request);
        return fail
            ? Flowable.error(new LlmHttpException(503, "unavailable", null))
            : Flowable.just(
                LlmResponse.builder().content(Content.fromParts(Part.fromText("ok"))).build());
      }

      @Override
      public BaseLlmConnection connect(LlmRequest request) {
        throw new UnsupportedOperationException();
      }
    };
  }

  private static InvocationContext context(String session, String agent) {
    return InvocationContext.builder()
        .agent(LlmAgent.builder().name(agent).build())
        .sessionService(new InMemorySessionService())
        .session(
            Session.builder(session)
                .appName("test")
                .userId("u")
                .state(Map.of("city", "Bengaluru"))
                .build())
        .build();
  }
}
