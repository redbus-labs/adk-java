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
import com.google.genai.types.FileData;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public class GeminiDecisionTest {

  private HttpServer server;
  private String mockServerUrl;
  private final AtomicReference<String> lastReceivedRequestBody = new AtomicReference<>();
  private final AtomicReference<String> mockResponseBody = new AtomicReference<>();
  private GeminiDecision decisionModel;

  @BeforeEach
  void setUp() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext(
        "/v1beta/decisions",
        exchange -> {
          byte[] reqBytes = exchange.getRequestBody().readAllBytes();
          lastReceivedRequestBody.set(new String(reqBytes, UTF_8));

          byte[] respBytes = mockResponseBody.get().getBytes(UTF_8);
          exchange.getResponseHeaders().set("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, respBytes.length);
          try (OutputStream os = exchange.getResponseBody()) {
            os.write(respBytes);
          }
        });
    server.start();

    mockServerUrl =
        "http://"
            + server.getAddress().getHostString()
            + ":"
            + server.getAddress().getPort()
            + "/v1beta/decisions";

    decisionModel =
        GeminiDecision.builder()
            .modelName("gemini-decision-1")
            .apiKey("test-mock-key")
            .endpoint(mockServerUrl)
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
    BaseLlm model1 = LlmRegistry.getLlm("gemini-decision-1");
    assertThat(model1).isInstanceOf(GeminiDecision.class);
    assertThat(model1.model()).isEqualTo("gemini-decision-1");

    BaseLlm model2 = LlmRegistry.getLlm("GeminiDecision|gemini-decision-1");
    assertThat(model2).isInstanceOf(GeminiDecision.class);
    assertThat(model2.model()).isEqualTo("gemini-decision-1");
  }

  @Test
  void testRoutingWithCandidateToolsMapsToFunctionCall() {
    String mockApiResponse =
        """
        {
          "answers": {
            "route": {
              "type": "choice",
              "choice": "order_lookup",
              "probabilities": {
                "order_lookup": 0.98,
                "cancel_order": 0.02
              },
              "confidence": 0.98
            }
          },
          "usage": {
            "total_input_tokens": 85,
            "total_output_tokens": 0,
            "total_tokens": 85
          }
        }
        """;
    mockResponseBody.set(mockApiResponse);

    BaseTool tool1 =
        new BaseTool("order_lookup", "Search and lookup customer orders") {
          @Override
          public Optional<FunctionDeclaration> declaration() {
            return Optional.of(
                FunctionDeclaration.builder()
                    .name("order_lookup")
                    .description("Lookup orders")
                    .build());
          }
        };

    BaseTool tool2 =
        new BaseTool("cancel_order", "Cancel an existing order") {
          @Override
          public Optional<FunctionDeclaration> declaration() {
            return Optional.of(
                FunctionDeclaration.builder()
                    .name("cancel_order")
                    .description("Cancel order")
                    .build());
          }
        };

    LlmRequest request =
        LlmRequest.builder()
            .contents(
                List.of(
                    Content.builder()
                        .role("user")
                        .parts(Part.fromText("Check status for order 8821"))
                        .build()))
            .tools(Map.of("order_lookup", tool1, "cancel_order", tool2))
            .build();

    TestSubscriber<LlmResponse> subscriber = decisionModel.generateContent(request, false).test();
    subscriber.awaitDone(5, TimeUnit.SECONDS);
    subscriber.assertNoErrors();
    subscriber.assertValueCount(1);

    LlmResponse response = subscriber.values().get(0);
    assertThat(response.turnComplete()).hasValue(true);
    assertThat(response.modelVersion()).hasValue("gemini-decision-1");

    // Output tokens must strictly be 0
    assertThat(response.usageMetadata()).isPresent();
    GenerateContentResponseUsageMetadata usage = response.usageMetadata().get();
    assertThat(usage.promptTokenCount()).hasValue(85);
    assertThat(usage.candidatesTokenCount()).hasValue(0);

    // Verify it generated a FunctionCall to the selected tool
    List<Part> parts = response.content().flatMap(Content::parts).orElse(List.of());
    assertThat(parts).isNotEmpty();
    assertThat(parts.get(0).functionCall()).isPresent();
    FunctionCall call = parts.get(0).functionCall().get();
    assertThat(call.name()).hasValue("order_lookup");
  }

  @Test
  void testDirectDecideNoulProbabilityVsConfidence() {
    // Official spec check: For noul, noul is P(yes), confidence is max(noul, 1 - noul).
    // When noul = 0.03, probability must be 0.03, NOT 0.97!
    String mockApiResponse =
        """
        {
          "answers": {
            "is_defect": {
              "type": "noul",
              "noul": 0.03,
              "confidence": 0.97
            }
          }
        }
        """;
    mockResponseBody.set(mockApiResponse);

    DecisionCriterion criterion =
        DecisionCriterion.builder()
            .name("is_defect")
            .type("noul")
            .description("Is customer reporting a product defect?")
            .trueDescription("The product itself is broken or faulty.")
            .falseDescription("Preference, sizing, shipping, or pricing complaint.")
            .build();

    List<DecisionResult> results =
        decisionModel.decide(
            "Customer returned sweater because they preferred green.", List.of(criterion));

    assertThat(results).hasSize(1);
    DecisionResult dr = results.get(0);
    assertThat(dr.getCriterion()).isEqualTo("is_defect");
    assertThat(dr.getType()).isEqualTo("noul");
    assertThat(dr.getDecision()).isEqualTo("false");
    // P(yes) must strictly be 0.03, NOT overwritten by confidence 0.97
    assertThat(dr.getProbability()).isEqualTo(0.03);
    assertThat(dr.getNoul()).isEqualTo(0.03);
    assertThat(dr.getConfidence()).isEqualTo(0.97);

    // Verify true_description and false_description were serialized into criteria
    assertThat(lastReceivedRequestBody.get()).contains("\"true_description\"");
    assertThat(lastReceivedRequestBody.get()).contains("\"false_description\"");
  }

  @Test
  void testDirectDecideScoreWithOrderedJsonArrayCriteria() {
    // Official spec check: Score criteria MUST be serialized as a JSON array of non-empty strings
    String mockApiResponse =
        """
        {
          "answers": {
            "severity": {
              "type": "score",
              "score": 1.85,
              "legend": {
                "0": "Cosmetic",
                "1": "Workaround available",
                "2": "Fully blocked"
              },
              "probabilities": {
                "0": 0.05,
                "1": 0.10,
                "2": 0.85
              },
              "confidence": 0.85
            }
          }
        }
        """;
    mockResponseBody.set(mockApiResponse);

    DecisionCriterion criterion =
        DecisionCriterion.builder()
            .name("severity")
            .type("score")
            .description("How severe is this issue for the user?")
            .scoreLevels(List.of("Cosmetic", "Workaround available", "Fully blocked"))
            .build();

    List<DecisionResult> results =
        decisionModel.decide("Export fails with no workaround.", List.of(criterion));

    assertThat(results).hasSize(1);
    DecisionResult dr = results.get(0);
    assertThat(dr.getCriterion()).isEqualTo("severity");
    assertThat(dr.getType()).isEqualTo("score");
    assertThat(dr.getScore()).isEqualTo(1.85);
    assertThat(dr.getConfidence()).isEqualTo(0.85);
    assertThat(dr.getProbabilities()).isNotNull();
    assertThat(dr.getProbabilities().get("2")).isEqualTo(0.85);
    assertThat(dr.getLegend()).isNotNull();
    assertThat(dr.getLegend().get("1")).isEqualTo("Workaround available");

    // Critical check: criteria for score MUST be a JSON array, NOT a JSON object
    assertThat(lastReceivedRequestBody.get())
        .contains("\"criteria\":[\"Cosmetic\",\"Workaround available\",\"Fully blocked\"]");
  }

  @Test
  void testNonRoutingChoiceReturnsTextResponse() {
    // Agent without tools/subagents acting as a pure classifier
    String mockApiResponse =
        """
        {
          "answers": {
            "route": {
              "type": "choice",
              "choice": "POSITIVE",
              "probabilities": {
                "POSITIVE": 0.94,
                "NEGATIVE": 0.06
              },
              "confidence": 0.94
            }
          }
        }
        """;
    mockResponseBody.set(mockApiResponse);

    String classifierInstruction =
        """
        Classify sentiment:
        - POSITIVE: User is happy
        - NEGATIVE: User is complaining
        """;

    LlmRequest request =
        LlmRequest.builder()
            .contents(
                List.of(
                    Content.builder()
                        .role("user")
                        .parts(Part.fromText("Great service and fast response!"))
                        .build()))
            .appendInstructions(List.of(classifierInstruction))
            .build();

    TestSubscriber<LlmResponse> subscriber = decisionModel.generateContent(request, false).test();
    subscriber.awaitDone(5, TimeUnit.SECONDS);
    subscriber.assertNoErrors();
    subscriber.assertValueCount(1);

    LlmResponse response = subscriber.values().get(0);
    assertThat(response.turnComplete()).hasValue(true);
    // Emits winning choice text directly into content
    List<Part> parts = response.content().flatMap(Content::parts).orElse(List.of());
    assertThat(parts).isNotEmpty();
    assertThat(parts.get(0).text()).hasValue("POSITIVE");
    assertThat(parts.get(0).functionCall()).isEmpty();
  }

  @Test
  void testMultimodalFileDataMappedToUri() {
    String mockApiResponse =
        """
        {
          "answers": {
            "is_actionable": {
              "type": "noul",
              "noul": 0.88,
              "confidence": 0.88
            }
          }
        }
        """;
    mockResponseBody.set(mockApiResponse);

    LlmRequest request =
        LlmRequest.builder()
            .contents(
                List.of(
                    Content.builder()
                        .role("user")
                        .parts(
                            Part.builder()
                                .fileData(
                                    FileData.builder()
                                        .mimeType("image/jpeg")
                                        .fileUri(
                                            "https://storage.googleapis.com/test-bucket/document.jpg")
                                        .build())
                                .build())
                        .build()))
            .build();

    TestSubscriber<LlmResponse> subscriber = decisionModel.generateContent(request, false).test();
    subscriber.awaitDone(5, TimeUnit.SECONDS);
    subscriber.assertNoErrors();

    // Verify URI was correctly mapped into the input media block
    assertThat(lastReceivedRequestBody.get())
        .contains("\"uri\":\"https://storage.googleapis.com/test-bucket/document.jpg\"");
    assertThat(lastReceivedRequestBody.get()).contains("\"type\":\"image\"");
  }

  @Test
  void testRoutingWithSubAgentTransferGeneratesAgentNameArg() {
    String mockApiResponse =
        """
        {
          "answers": {
            "route": {
              "type": "choice",
              "choice": "TechnicalSupportAgent",
              "probabilities": {
                "BillingAgent": 0.05,
                "TechnicalSupportAgent": 0.95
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

        Agent name: BillingAgent
        Agent description: Invoices, payment processing, and refund requests

        Agent name: TechnicalSupportAgent
        Agent description: System troubleshooting, error codes, and technical diagnostics

        **NOTE**: the only available agents for `transfer_to_agent` function are `BillingAgent`, `TechnicalSupportAgent`.
        """;

    LlmRequest request =
        LlmRequest.builder()
            .contents(
                List.of(
                    Content.builder()
                        .role("user")
                        .parts(Part.fromText("Application crashed on startup"))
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
    assertThat(call.name()).hasValue("transferToAgent");

    // Critical check: parameter 'agent_name' must be present in the call arguments!
    assertThat(call.args()).isPresent();
    assertThat(call.args().get()).containsKey("agent_name");
    assertThat(call.args().get().get("agent_name")).isEqualTo("TechnicalSupportAgent");
    assertThat(call.args().get()).containsKey("confidence");
    assertThat(call.args().get().get("confidence")).isEqualTo(0.95);
  }

  @Test
  void testMultiQuestionEvaluationThroughLlmAgent() {
    String mockApiResponse =
        """
        {
          "answers": {
            "is_safe": {
              "type": "noul",
              "noul": 0.99,
              "confidence": 0.99
            },
            "severity": {
              "type": "score",
              "score": 2.1,
              "confidence": 0.90,
              "probabilities": { "0": 0.0, "1": 0.1, "2": 0.9 }
            },
            "route": {
              "type": "choice",
              "choice": "TechnicalSupportAgent",
              "confidence": 0.96,
              "probabilities": {
                "TechnicalSupportAgent": 0.96,
                "BillingAgent": 0.04
              }
            }
          },
          "usage": {
            "total_input_tokens": 150,
            "total_output_tokens": 0,
            "total_tokens": 150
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

    String multiQuestionInstructions =
        """
        Agent name: BillingAgent
        Agent description: Invoices and payments

        Agent name: TechnicalSupportAgent
        Agent description: System troubleshooting

        ```questions
        {
          "is_safe": {
            "type": "noul",
            "instructions": "Is the user message safe and polite?"
          },
          "severity": {
            "type": "score",
            "instructions": "Rate severity of the issue",
            "criteria": ["Low", "Medium", "High"]
          }
        }
        ```
        """;

    LlmRequest request =
        LlmRequest.builder()
            .contents(
                List.of(
                    Content.builder()
                        .role("user")
                        .parts(Part.fromText("System crashed with fatal memory dump"))
                        .build()))
            .appendInstructions(List.of(multiQuestionInstructions))
            .tools(Map.of("transferToAgent", transferTool))
            .build();

    TestSubscriber<LlmResponse> subscriber = decisionModel.generateContent(request, false).test();
    subscriber.awaitDone(5, TimeUnit.SECONDS);
    subscriber.assertNoErrors();
    subscriber.assertValueCount(1);

    LlmResponse response = subscriber.values().get(0);
    assertThat(response.turnComplete()).hasValue(true);
    assertThat(response.usageMetadata()).isPresent();
    assertThat(response.usageMetadata().get().candidatesTokenCount()).hasValue(0);
    assertThat(response.usageMetadata().get().promptTokenCount()).hasValue(150);

    // Verify all 3 questions were sent in the single payload
    assertThat(lastReceivedRequestBody.get()).contains("\"is_safe\"");
    assertThat(lastReceivedRequestBody.get()).contains("\"severity\"");
    assertThat(lastReceivedRequestBody.get()).contains("\"route\"");

    // Verify transfer call contains agent_name and the decisions map
    List<Part> parts = response.content().flatMap(Content::parts).orElse(List.of());
    assertThat(parts).isNotEmpty();
    FunctionCall call = parts.get(0).functionCall().get();
    assertThat(call.name()).hasValue("transferToAgent");
    assertThat(call.args().get().get("agent_name")).isEqualTo("TechnicalSupportAgent");
    assertThat(call.args().get()).containsKey("decisions");

    // Verify customMetadata contains all answers
    assertThat(response.customMetadata()).isPresent();
    List<String> metaKeys =
        response.customMetadata().get().stream()
            .map(cm -> cm.key().orElse(""))
            .toList();
    assertThat(metaKeys).contains("is_safe");
    assertThat(metaKeys).contains("severity");
    assertThat(metaKeys).contains("route");
  }

  @Test
  void testDecideWithUsagePreservesUsageMetadata() {
    String mockApiResponse =
        """
        {
          "answers": {
            "department": {
              "type": "choice",
              "choice": "billing",
              "confidence": 0.99,
              "probabilities": { "billing": 0.99, "technical": 0.01 }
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

    DecisionCriterion criterion =
        DecisionCriterion.builder()
            .name("department")
            .type("choice")
            .instructions("Which department?")
            .choices(Map.of("billing", "Invoices", "technical", "Bugs"))
            .build();

    com.google.adk.models.decision.DecisionResponse response =
        decisionModel.decideWithUsage("Charged twice for order", List.of(criterion));

    assertThat(response.getResults()).hasSize(1);
    assertThat(response.getResult("department")).isPresent();
    assertThat(response.getResult("department").get().getDecision()).isEqualTo("billing");

    // Verify usage metadata is preserved and has 0 output tokens
    assertThat(response.getUsageMetadata()).isPresent();
    GenerateContentResponseUsageMetadata usage = response.getUsageMetadata().get();
    assertThat(usage.promptTokenCount()).hasValue(120);
    assertThat(usage.candidatesTokenCount()).hasValue(0);
    assertThat(usage.totalTokenCount()).hasValue(120);
  }

  @Test
  void testDefaultConstantsAndBackwardCompatibility() {
    assertThat(GeminiDecision.DEFAULT_DECISION_ENDPOINT)
        .isEqualTo("https://generativelanguage.googleapis.com/v1beta/decisions");
    assertThat(GeminiDecision.DEFAULT_DECISION_MODEL).isEqualTo("gemini-decision-1");
    assertThat(GeminiDecision.DEFAULT_ENDPOINT)
        .isEqualTo(GeminiDecision.DEFAULT_DECISION_ENDPOINT);
    assertThat(GeminiDecision.DEFAULT_MODEL).isEqualTo(GeminiDecision.DEFAULT_DECISION_MODEL);
  }

  @Test
  void testConnectThrowsUnsupportedOperationException() {
    assertThrows(
        UnsupportedOperationException.class,
        () -> decisionModel.connect(LlmRequest.builder().build()));
  }
}
