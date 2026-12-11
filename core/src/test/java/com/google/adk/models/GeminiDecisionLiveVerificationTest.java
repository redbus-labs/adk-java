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

import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.LlmAgent;
import com.google.adk.artifacts.InMemoryArtifactService;
import com.google.adk.events.Event;
import com.google.adk.sessions.InMemorySessionService;
import com.google.adk.sessions.Session;
import com.google.genai.types.Content;
import com.google.genai.types.Part;
import io.reactivex.rxjava3.core.Flowable;
import java.util.List;
import org.junit.jupiter.api.Test;

public class GeminiDecisionLiveVerificationTest {

  private static class DummySubAgent extends BaseAgent {
    public DummySubAgent(String name, String description) {
      super(name, description, null, null, null);
    }

    @Override
    protected Flowable<Event> runAsyncImpl(InvocationContext context) {
      return Flowable.just(
          Event.builder()
              .id(context.newUuid())
              .author(name())
              .content(Content.fromParts(Part.fromText("Executed " + name())))
              .build());
    }

    @Override
    protected Flowable<Event> runLiveImpl(InvocationContext context) {
      return runAsyncImpl(context);
    }
  }

  @Test
  void testLiveRouterRoutingWithGeminiDecision() {
    String apiKey = System.getenv("GOOGLE_API_KEY");
    if (apiKey == null || apiKey.isBlank()) {
      apiKey = System.getenv("GEMINI_API_KEY");
    }
    if (apiKey == null || apiKey.isBlank()) {
      System.out.println("Skipping test: no GOOGLE_API_KEY or GEMINI_API_KEY in environment.");
      return;
    }

    // 1. Create sub-agents as generic leaf domain agents
    BaseAgent billingAgent =
        new DummySubAgent(
            "BillingAgent",
            "Handles invoice inquiries, billing statements, chargebacks, and refund requests");

    BaseAgent orderAgent =
        new DummySubAgent(
            "OrderManagementAgent",
            "Handles order status lookup, delivery tracking, and order modifications");

    BaseAgent techSupportAgent =
        new DummySubAgent(
            "TechnicalSupportAgent",
            "Technical FAQs, software crashes, error code diagnostics, and system requirements");

    // 2. Create the Router with GeminiDecision as the routing model
    LlmAgent router =
        LlmAgent.builder()
            .name("SupportRouter")
            .description(
                "Router agent that classifies user intent and selects the right department")
            .model(new GeminiDecision("gemini-decision-1", apiKey))
            .instruction(
                """
                Select the most appropriate agent based on the user's request:
                - BillingAgent: Questions about invoices, duplicate charges, payment methods, or refund requests.
                - OrderManagementAgent: Where is my order, shipment tracking, delivery updates, and order changes.
                - TechnicalSupportAgent: Application crash, error codes, bugs, system requirements, and troubleshooting.
                """)
            .subAgents(billingAgent, orderAgent, techSupportAgent)
            .build();

    // 3. Test Query 1: Order tracking query
    InMemorySessionService sessionService1 = new InMemorySessionService();
    Session session1 = sessionService1.createSession("test-app", "user1").blockingGet();
    Content userMsg1 =
        Content.builder()
            .role("user")
            .parts(
                Part.fromText(
                    "Where is my package and what is the delivery status for order 8821?"))
            .build();
    sessionService1
        .appendEvent(session1, Event.builder().id("e1").author("user").content(userMsg1).build())
        .blockingGet();

    InvocationContext context1 =
        InvocationContext.builder()
            .sessionService(sessionService1)
            .artifactService(new InMemoryArtifactService())
            .invocationId("inv-1")
            .agent(router)
            .session(session1)
            .userContent(userMsg1)
            .build();

    List<Event> events1 = router.runAsync(context1).toList().blockingGet();

    String transferredAgent1 =
        events1.stream()
            .filter(e -> e.actions().transferToAgent().isPresent())
            .map(e -> e.actions().transferToAgent().get())
            .findFirst()
            .orElse(null);

    assertThat(transferredAgent1).isEqualTo("OrderManagementAgent");
    boolean targetExecuted1 =
        events1.stream().anyMatch(e -> "OrderManagementAgent".equals(e.author()));
    assertThat(targetExecuted1).isTrue();
    System.out.println(
        "LIVE ROUTING TEST 1 PASSED: Routed order tracking -> OrderManagementAgent!");

    // 4. Test Query 2: Technical support query
    InMemorySessionService sessionService2 = new InMemorySessionService();
    Session session2 = sessionService2.createSession("test-app", "user2").blockingGet();
    Content userMsg2 =
        Content.builder()
            .role("user")
            .parts(Part.fromText("Application crashed on startup with error code ERR_CONN_RESET"))
            .build();
    sessionService2
        .appendEvent(session2, Event.builder().id("e2").author("user").content(userMsg2).build())
        .blockingGet();

    InvocationContext context2 =
        InvocationContext.builder()
            .sessionService(sessionService2)
            .artifactService(new InMemoryArtifactService())
            .invocationId("inv-2")
            .agent(router)
            .session(session2)
            .userContent(userMsg2)
            .build();

    List<Event> events2 = router.runAsync(context2).toList().blockingGet();

    String transferredAgent2 =
        events2.stream()
            .filter(e -> e.actions().transferToAgent().isPresent())
            .map(e -> e.actions().transferToAgent().get())
            .findFirst()
            .orElse(null);

    assertThat(transferredAgent2).isEqualTo("TechnicalSupportAgent");
    boolean targetExecuted2 =
        events2.stream().anyMatch(e -> "TechnicalSupportAgent".equals(e.author()));
    assertThat(targetExecuted2).isTrue();
    System.out.println(
        "LIVE ROUTING TEST 2 PASSED: Routed crash diagnostic -> TechnicalSupportAgent!");
  }
}
