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

import static com.google.common.truth.Truth.assertThat;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.adk.models.decision.DecisionCriterion;
import com.google.adk.models.decision.DecisionResult;
import com.google.adk.tools.BaseTool;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.Part;
import com.sun.net.httpserver.HttpServer;
import io.reactivex.rxjava3.subscribers.TestSubscriber;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public class GeminiDecisionTest {

  private HttpServer server;
  private GeminiDecision decisionModel;
  private final AtomicReference<String> mockResponseBody = new AtomicReference<>("{}");
  private final AtomicReference<String> lastReceivedRequestBody = new AtomicReference<>("");
  private final AtomicReference<String> lastApiKeyHeader = new AtomicReference<>("");

  @BeforeEach
  void setUp() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext(
        "/v1beta/decisions",
        exchange -> {
          lastApiKeyHeader.set(exchange.getRequestHeaders().getFirst("x-goog-api-key"));
          byte[] requestBytes = exchange.getRequestBody().readAllBytes();
          lastReceivedRequestBody.set(new String(requestBytes, UTF_8));

          byte[] responseBytes = mockResponseBody.get().getBytes(UTF_8);
          exchange.getResponseHeaders().set("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, responseBytes.length);
          try (OutputStream os = exchange.getResponseBody()) {
            os.write(responseBytes);
          }
        });
    server.start();

    String endpointUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1beta/decisions";

    decisionModel =
        GeminiDecision.builder()
            .modelName("gemini-decision-1")
            .apiKey("test-gemini-key")
            .endpoint(endpointUrl)
            .httpClient(new OkHttpClient())
            .build();
  }

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.stop(0);
    }
  }

  @Test
  void testRegistryResolution() {
    BaseLlm llm1 = LlmRegistry.getLlm("gemini-decision-1");
    assertThat(llm1).isInstanceOf(GeminiDecision.class);
    assertThat(llm1.model()).isEqualTo("gemini-decision-1");

    BaseLlm llm2 = LlmRegistry.getLlm("GeminiDecision|my-custom-decision");
    assertThat(llm2).isInstanceOf(GeminiDecision.class);
    assertThat(llm2.model()).isEqualTo("my-custom-decision");
  }

  @Test
  void testRoutingWithCandidateToolsMapsToFunctionCall() throws Exception {
    String mockApiResponse =
        """
        {
          "answers": {
            "route": {
              "type": "choice",
              "choice": "PlanningAgent",
              "probabilities": {
                "PlanningAgent": 0.94,
                "FAQAgent": 0.04,
                "MyTrips": 0.02
              },
              "confidence": 0.94
            }
          },
          "usage": {
            "total_input_tokens": 120,
            "total_output_tokens": 0,
            "total_tokens": 120
          }
        }
        """;
    mockResponseBody.set(mockApiResponse);

    BaseTool planningTool =
        new BaseTool("PlanningAgent", "Handles bus searches and multi-leg routes") {
          @Override
          public Optional<FunctionDeclaration> declaration() {
            return Optional.of(
                FunctionDeclaration.builder()
                    .name("PlanningAgent")
                    .description("Handles bus searches and multi-leg routes")
                    .build());
          }
        };

    BaseTool faqTool =
        new BaseTool("FAQAgent", "Answers generic policy and bus questions") {
          @Override
          public Optional<FunctionDeclaration> declaration() {
            return Optional.of(
                FunctionDeclaration.builder()
                    .name("FAQAgent")
                    .description("Answers generic policy and bus questions")
                    .build());
          }
        };

    LlmRequest request =
        LlmRequest.builder()
            .contents(
                List.of(
                    Content.builder()
                        .role("user")
                        .parts(Part.fromText("Show buses from Bangalore to Chennai tomorrow"))
                        .build()))
            .appendInstructions(
                List.of(
                    "You are a router.\n- PlanningAgent: Custom routing description for planning.\n- FAQAgent: Custom FAQ description."))
            .tools(Map.of("PlanningAgent", planningTool, "FAQAgent", faqTool))
            .build();

    TestSubscriber<LlmResponse> subscriber = decisionModel.generateContent(request, false).test();

    subscriber.awaitDone(5, TimeUnit.SECONDS);
    subscriber.assertNoErrors();
    subscriber.assertValueCount(1);

    LlmResponse response = subscriber.values().get(0);
    assertThat(response.partial()).hasValue(false);
    assertThat(response.turnComplete()).hasValue(true);
    assertThat(response.modelVersion()).hasValue("gemini-decision-1");

    // Must contain a FunctionCall for PlanningAgent
    List<Part> parts = response.content().flatMap(Content::parts).orElse(List.of());
    assertThat(parts).isNotEmpty();
    assertThat(parts.get(0).functionCall()).isPresent();

    FunctionCall call = parts.get(0).functionCall().get();
    assertThat(call.name()).hasValue("PlanningAgent");
    assertThat(call.args()).isPresent();
    assertThat(call.args().get().get("confidence")).isEqualTo(0.94);

    // Verify token usage: 0 output tokens
    assertThat(response.usageMetadata()).isPresent();
    assertThat(response.usageMetadata().get().promptTokenCount()).hasValue(120);
    assertThat(response.usageMetadata().get().candidatesTokenCount()).hasValue(0);

    // Verify HTTP request headers and payload
    assertThat(lastApiKeyHeader.get()).isEqualTo("test-gemini-key");
    assertThat(lastReceivedRequestBody.get()).contains("\"model\":\"gemini-decision-1\"");
    assertThat(lastReceivedRequestBody.get()).contains("Custom routing description for planning");
  }

  @Test
  void testNoulEvaluation() {
    String mockApiResponse =
        """
        {
          "answers": {
            "is_actionable": {
              "type": "noul",
              "noul": 0.88,
              "confidence": 0.88
            }
          },
          "usage": {
            "total_input_tokens": 50,
            "total_output_tokens": 0,
            "total_tokens": 50
          }
        }
        """;
    mockResponseBody.set(mockApiResponse);

    LlmRequest request =
        LlmRequest.builder()
            .contents(
                List.of(Content.builder().role("user").parts(Part.fromText("Help me")).build()))
            .build();

    TestSubscriber<LlmResponse> subscriber = decisionModel.generateContent(request, true).test();
    subscriber.awaitDone(5, TimeUnit.SECONDS);
    subscriber.assertNoErrors();
    subscriber.assertValueCount(1);

    LlmResponse response = subscriber.values().get(0);
    String text = response.content().flatMap(Content::parts).get().get(0).text().get();
    assertThat(text).contains("noul");
    assertThat(text).contains("0.88");
  }

  @Test
  void testDirectDecideImplementation() {
    String mockApiResponse =
        """
        {
          "answers": {
            "refund_request": {
              "type": "choice",
              "choice": "yes",
              "probabilities": { "yes": 0.95, "no": 0.05 },
              "confidence": 0.95
            }
          }
        }
        """;
    mockResponseBody.set(mockApiResponse);

    DecisionCriterion criterion = new DecisionCriterion();
    criterion.setName("refund_request");
    criterion.setType("choice");
    criterion.setDescription("Is user asking for a refund?");
    criterion.setChoices(Map.of("yes", "User wants refund", "no", "Other"));

    List<DecisionResult> results =
        decisionModel.decide("I want my ticket cancelled and refund", List.of(criterion));

    assertThat(results).hasSize(1);
    DecisionResult dr = results.get(0);
    assertThat(dr.getCriterion()).isEqualTo("refund_request");
    assertThat(dr.getDecision()).isEqualTo("yes");
    assertThat(dr.getProbability()).isEqualTo(0.95);
  }

  @Test
  void testRoutingWithSubAgentTransferGeneratesAgentNameArg() {
    String mockApiResponse =
        """
        {
          "answers": {
            "route": {
              "type": "choice",
              "choice": "FAQAgentNew",
              "probabilities": {
                "PlanningAgent": 0.05,
                "FAQAgentNew": 0.95
              },
              "confidence": 0.95
            }
          },
          "usage": {
            "total_input_tokens": 100,
            "total_output_tokens": 0,
            "total_tokens": 100
          }
        }
        """;
    mockResponseBody.set(mockApiResponse);

    BaseTool transferTool =
        new BaseTool("transferToAgent", "Transfer the question to another agent") {
          @Override
          public Optional<FunctionDeclaration> declaration() {
            return Optional.of(
                FunctionDeclaration.builder()
                    .name("transferToAgent")
                    .description("Transfer to another agent")
                    .build());
          }
        };

    String targetAgentsInstructions =
        """
        You have a list of other agents to transfer to:

        Agent name: PlanningAgent
        Agent description: Multi-leg journeys and bus searches

        Agent name: FAQAgentNew
        Agent description: General bus travel FAQs and booking policies

        **NOTE**: the only available agents for `transfer_to_agent` function are `PlanningAgent`, `FAQAgentNew`.
        """;

    LlmRequest request =
        LlmRequest.builder()
            .contents(
                List.of(
                    Content.builder()
                        .role("user")
                        .parts(Part.fromText("how to book tickets"))
                        .build()))
            .appendInstructions(List.of(targetAgentsInstructions))
            .tools(Map.of("transferToAgent", transferTool))
            .build();

    TestSubscriber<LlmResponse> subscriber = decisionModel.generateContent(request, false).test();
    subscriber.awaitDone(5, TimeUnit.SECONDS);
    subscriber.assertNoErrors();
    subscriber.assertValueCount(1);

    LlmResponse response = subscriber.values().get(0);
    List<Part> parts = response.content().flatMap(Content::parts).orElse(List.of());
    assertThat(parts).isNotEmpty();
    assertThat(parts.get(0).functionCall()).isPresent();

    FunctionCall call = parts.get(0).functionCall().get();
    // Must call transferToAgent with the required agent_name argument
    assertThat(call.name()).hasValue("transferToAgent");
    assertThat(call.args()).isPresent();
    assertThat(call.args().get().get("agent_name")).isEqualTo("FAQAgentNew");
    assertThat(call.args().get().get("confidence")).isEqualTo(0.95);

    // Verify decisions API criteria included both agents
    assertThat(lastReceivedRequestBody.get()).contains("\"PlanningAgent\"");
    assertThat(lastReceivedRequestBody.get()).contains("\"FAQAgentNew\"");
    // transferToAgent itself must NOT be sent as a choice to decisions API
    assertThat(lastReceivedRequestBody.get()).doesNotContain("\"transferToAgent\":");
  }

  @Test
  void testConnectThrowsUnsupportedOperationException() {
    assertThrows(
        UnsupportedOperationException.class,
        () -> decisionModel.connect(LlmRequest.builder().build()));
  }
}
