/*
 * Copyright 2025 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.google.adk.models;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.adk.models.errors.LlmHttpException;
import com.google.genai.types.Content;
import com.google.genai.types.Blob;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.Part;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import software.amazon.awssdk.core.document.Document;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeAsyncClient;
import software.amazon.awssdk.services.bedrockruntime.model.AccessDeniedException;
import software.amazon.awssdk.services.bedrockruntime.model.ContentBlock;
import software.amazon.awssdk.services.bedrockruntime.model.ContentBlockDelta;
import software.amazon.awssdk.services.bedrockruntime.model.ContentBlockStart;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseOutput;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseRequest;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseResponse;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseStreamOutput;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseStreamRequest;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseStreamResponseHandler;
import software.amazon.awssdk.services.bedrockruntime.model.Message;
import software.amazon.awssdk.services.bedrockruntime.model.StopReason;
import software.amazon.awssdk.services.bedrockruntime.model.TokenUsage;
import software.amazon.awssdk.services.bedrockruntime.model.ToolUseBlock;
import software.amazon.awssdk.services.bedrockruntime.model.ToolUseBlockDelta;
import software.amazon.awssdk.services.bedrockruntime.model.ToolUseBlockStart;
import software.amazon.awssdk.services.bedrockruntime.model.conversestreamoutput.DefaultContentBlockDelta;
import software.amazon.awssdk.services.bedrockruntime.model.conversestreamoutput.DefaultContentBlockStart;
import software.amazon.awssdk.services.bedrockruntime.model.conversestreamoutput.DefaultMetadata;

@RunWith(JUnit4.class)
public final class BedrockBaseLMTest {

  private static Part call(String id, String name) {
    FunctionCall.Builder builder = FunctionCall.builder().name(name).args(Map.of());
    if (id != null) builder.id(id);
    return Part.builder().functionCall(builder.build()).build();
  }

  private static Part result(String id, String name) {
    FunctionResponse.Builder builder = FunctionResponse.builder().name(name).response(Map.of("ok", true));
    if (id != null) builder.id(id);
    return Part.builder().functionResponse(builder.build()).build();
  }

  private static Content turn(String role, Part... parts) {
    return Content.builder().role(role).parts(parts).build();
  }

  @Test
  public void repeatedToolCalls_useResponseIdsEvenOutOfOrder() {
    Content calls = turn("model", call("call_1", "lookup"), call("call_2", "lookup"));
    Content results = turn("user", result("call_2", "lookup"), result("call_1", "lookup"));
    JSONArray messages = BedrockBaseLM.buildMessagesFromContents(List.of(calls, results));
    JSONArray blocks = messages.getJSONObject(1).getJSONArray("content");
    assertThat(blocks.getJSONObject(0).getJSONObject("toolResult").getString("toolUseId")).isEqualTo("call_2");
    assertThat(blocks.getJSONObject(1).getJSONObject("toolResult").getString("toolUseId")).isEqualTo("call_1");
  }

  @Test
  public void missingResponseId_withRepeatedName_failsRatherThanGuessing() {
    Content calls = turn("model", call("call_1", "lookup"), call("call_2", "lookup"));
    Content results = turn("user", result(null, "lookup"));
    assertThrows(IllegalArgumentException.class,
        () -> BedrockBaseLM.buildMessagesFromContents(List.of(calls, results)));
  }

  @Test
  public void toolCalls_matchMissingAndInvalidIdsAndAvoidReservedIds() {
    List<Content> history = List.of(
        turn("model", call(null, "first"), call("invalid/id", "second"), call("bedrock_tool_0", "third")),
        turn("user", result("invalid/id", "second"), result(null, "first"), result("bedrock_tool_0", "third")));
    JSONArray messages = BedrockBaseLM.buildMessagesFromContents(history);
    JSONArray calls = messages.getJSONObject(0).getJSONArray("content");
    JSONArray results = messages.getJSONObject(1).getJSONArray("content");
    assertThat(calls.getJSONObject(0).getJSONObject("toolUse").getString("toolUseId")).isEqualTo("bedrock_tool_1");
    assertThat(calls.getJSONObject(1).getJSONObject("toolUse").getString("toolUseId")).isEqualTo("bedrock_tool_2");
    assertThat(results.getJSONObject(0).getJSONObject("toolResult").getString("toolUseId")).isEqualTo("bedrock_tool_2");
    assertThat(results.getJSONObject(1).getJSONObject("toolResult").getString("toolUseId")).isEqualTo("bedrock_tool_1");
    assertThat(results.getJSONObject(2).getJSONObject("toolResult").getString("toolUseId")).isEqualTo("bedrock_tool_0");
  }

  @Test
  public void toolCalls_repeatedTurnsAndDifferentNamesRemainDistinct() {
    List<Content> history = List.of(
        turn("model", call("a", "lookup"), call("b", "other")),
        turn("user", result("b", "other"), result("a", "lookup")),
        turn("model", call("c", "lookup")), turn("user", result("c", "lookup")));
    JSONArray messages = BedrockBaseLM.buildMessagesFromContents(history);
    assertThat(messages.getJSONObject(3).getJSONArray("content").getJSONObject(0)
        .getJSONObject("toolResult").getString("toolUseId")).isEqualTo("c");
  }

  @Test
  public void invalidToolHistories_failClearly() {
    List<List<Content>> invalid = List.of(
        List.of(turn("user", result("missing", "lookup"))),
        List.of(turn("model", call("a", "lookup")), turn("user", result("a", "wrong"))),
        List.of(turn("model", call("a", "lookup"), call("a", "lookup"))),
        List.of(turn("model", call("a", "lookup")), turn("user", result("a", "lookup"), result("a", "lookup"))),
        List.of(turn("model", call(null, "lookup"), call(null, "lookup")), turn("user", result(null, "lookup"))));
    for (List<Content> history : invalid) {
      assertThrows(IllegalArgumentException.class, () -> BedrockBaseLM.buildMessagesFromContents(history));
    }
  }

  @Test
  public void toolHistoryAndAttachment_surviveJsonAndSdkConversion() {
    byte[] image = {4, 5, 6};
    List<Content> history = List.of(turn("model", call("a", "lookup"), call("b", "lookup")),
        turn("user", result("b", "lookup"), result("a", "lookup"), Part.fromBytes(image, "image/webp")));
    JSONArray messages = BedrockBaseLM.buildMessagesFromContents(history);
    JSONObject payload = BedrockBaseLM.buildConversePayload(new JSONArray(), messages, null);
    assertThat(payload.getJSONArray("messages").getJSONObject(1).getJSONArray("content").getJSONObject(0)
        .getJSONObject("toolResult").getString("toolUseId")).isEqualTo("b");
    ConverseRequest request = BedrockBaseLM.buildSdkConverseRequest("model", new JSONArray(), messages, null);
    assertThat(request.messages().get(1).content().get(1).toolResult().toolUseId()).isEqualTo("a");
    assertThat(request.messages().get(1).content().get(2).image().source().bytes().asByteArray()).isEqualTo(image);
  }

  @Test
  public void attachments_preservedInJsonAndSdkRequest() {
    byte[] bytes = {1, 2, 3, 4};
    Content content = Content.builder().role("user").parts(
        Part.fromText("Describe"), Part.fromBytes(bytes, "image/jpeg"),
        Part.fromBytes(bytes, "image/png"), Part.fromBytes(bytes, "image/webp"),
        Part.fromBytes(bytes, "application/pdf")).build();
    JSONArray messages = BedrockBaseLM.buildMessagesFromContents(List.of(content));
    JSONArray blocks = messages.getJSONObject(0).getJSONArray("content");
    JSONObject bearerPayload = BedrockBaseLM.buildConversePayload(new JSONArray(), messages, null);
    assertThat(bearerPayload.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
        .getJSONObject(3).getJSONObject("image").getJSONObject("source").getString("bytes"))
        .isEqualTo(java.util.Base64.getEncoder().encodeToString(bytes));
    assertThat(blocks.length()).isEqualTo(5);
    for (int i = 1; i <= 3; i++) {
      JSONObject image = blocks.getJSONObject(i).getJSONObject("image");
      assertThat(image.getString("format")).isEqualTo(List.of("jpeg", "png", "webp").get(i - 1));
      assertThat(java.util.Base64.getDecoder().decode(image.getJSONObject("source").getString("bytes")))
          .isEqualTo(bytes);
    }
    assertThat(blocks.getJSONObject(4).getJSONObject("document").getString("format")).isEqualTo("pdf");
    ConverseRequest request = BedrockBaseLM.buildSdkConverseRequest("model", new JSONArray(), messages, null);
    assertThat(request.messages().get(0).content().get(3).image().source().bytes().asByteArray()).isEqualTo(bytes);
    assertThat(request.messages().get(0).content().get(4).document().source().bytes().asByteArray()).isEqualTo(bytes);
  }

  @Test
  public void pdfOnly_addsTextAndRejectsUnsupportedAndEmptyData() {
    Content pdf = Content.fromParts(Part.fromBytes(new byte[] {1}, "application/pdf"));
    JSONArray blocks = BedrockBaseLM.buildMessagesFromContents(List.of(pdf)).getJSONObject(0).getJSONArray("content");
    assertThat(blocks.toString()).contains("document");
    assertThat(blocks.toString()).contains("text");
    Content unknown = Content.fromParts(Part.fromBytes(new byte[] {1}, "image/tiff"));
    assertThrows(IllegalArgumentException.class, () -> BedrockBaseLM.buildMessagesFromContents(List.of(unknown)));
    Content empty = Content.fromParts(Part.fromBytes(new byte[0], "image/png"));
    assertThrows(IllegalArgumentException.class, () -> BedrockBaseLM.buildMessagesFromContents(List.of(empty)));
    Content missingMime = Content.fromParts(Part.builder().inlineData(Blob.builder().data(new byte[] {1}).build()).build());
    assertThrows(IllegalArgumentException.class, () -> BedrockBaseLM.buildMessagesFromContents(List.of(missingMime)));
    Content assistant = Content.builder().role("model").parts(Part.fromBytes(new byte[] {1}, "image/png")).build();
    assertThrows(IllegalArgumentException.class, () -> BedrockBaseLM.buildMessagesFromContents(List.of(assistant)));
  }

  @Test
  public void converseMediaTypes_preserveInlineBytesAndS3References() {
    Map<String, String> types = Map.ofEntries(
        Map.entry("image/jpeg", "image:jpeg"), Map.entry("image/png", "image:png"),
        Map.entry("image/webp", "image:webp"), Map.entry("image/gif", "image:gif"),
        Map.entry("application/pdf", "document:pdf"),
        Map.entry("text/csv", "document:csv"),
        Map.entry("application/msword", "document:doc"),
        Map.entry("application/vnd.openxmlformats-officedocument.wordprocessingml.document", "document:docx"),
        Map.entry("application/vnd.ms-excel", "document:xls"),
        Map.entry("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "document:xlsx"),
        Map.entry("text/html", "document:html"), Map.entry("text/plain", "document:txt"),
        Map.entry("text/markdown", "document:md"), Map.entry("video/mp4", "video:mp4"),
        Map.entry("video/x-matroska", "video:mkv"), Map.entry("video/quicktime", "video:mov"),
        Map.entry("video/webm", "video:webm"), Map.entry("video/x-flv", "video:flv"),
        Map.entry("video/mpeg", "video:mpeg"), Map.entry("video/mpg", "video:mpg"),
        Map.entry("video/x-ms-wmv", "video:wmv"), Map.entry("video/3gpp", "video:three_gp"),
        Map.entry("audio/mp3", "audio:mp3"), Map.entry("audio/opus", "audio:opus"),
        Map.entry("audio/wav", "audio:wav"), Map.entry("audio/aac", "audio:aac"),
        Map.entry("audio/flac", "audio:flac"), Map.entry("audio/mp4", "audio:mp4"),
        Map.entry("audio/ogg", "audio:ogg"), Map.entry("audio/mkv", "audio:mkv"),
        Map.entry("audio/mka", "audio:mka"), Map.entry("audio/x-aac", "audio:x-aac"),
        Map.entry("audio/m4a", "audio:m4a"), Map.entry("audio/mpeg", "audio:mpeg"),
        Map.entry("audio/mpga", "audio:mpga"), Map.entry("audio/pcm", "audio:pcm"),
        Map.entry("audio/webm", "audio:webm"));
    byte[] data = {1, 2, 3};
    for (var entry : types.entrySet()) {
      String[] expected = entry.getValue().split(":");
      for (Part part : List.of(Part.fromBytes(data, entry.getKey() + "; charset=UTF-8"),
          Part.fromUri("s3://example-bucket/object", entry.getKey()))) {
        JSONArray messages = BedrockBaseLM.buildMessagesFromContents(List.of(Content.fromParts(part)));
        JSONObject block = messages.getJSONObject(0).getJSONArray("content").getJSONObject(0)
            .getJSONObject(expected[0]);
        assertThat(block.getString("format")).isEqualTo(expected[1]);
        ConverseRequest request = BedrockBaseLM.buildSdkConverseRequest("model", new JSONArray(), messages, null);
        ContentBlock sdk = request.messages().get(0).content().get(0);
        SdkBytes sdkBytes = switch (expected[0]) {
          case "image" -> sdk.image().source().bytes();
          case "document" -> sdk.document().source().bytes();
          case "video" -> sdk.video().source().bytes();
          case "audio" -> sdk.audio().source().bytes();
          default -> throw new AssertionError(expected[0]);
        };
        var sdkLocation = switch (expected[0]) {
          case "image" -> sdk.image().source().s3Location();
          case "document" -> sdk.document().source().s3Location();
          case "video" -> sdk.video().source().s3Location();
          case "audio" -> sdk.audio().source().s3Location();
          default -> throw new AssertionError(expected[0]);
        };
        JSONObject source = block.getJSONObject("source");
        if (source.has("bytes")) {
          assertThat(java.util.Base64.getDecoder().decode(source.getString("bytes"))).isEqualTo(data);
          assertThat(sdkBytes.asByteArray()).isEqualTo(data);
        } else {
          assertThat(source.getJSONObject("s3Location").getString("uri")).isEqualTo("s3://example-bucket/object");
          assertThat(sdkLocation.uri()).isEqualTo("s3://example-bucket/object");
        }
        assertThat(sdk.toString()).contains(expected[1]);
      }
    }
  }

  @Test
  public void fileData_rejectsUnsupportedOrMalformedReferences() {
    for (String uri : List.of("https://example.com/image.png", "gs://bucket/file", "s3://bucket", "file:///tmp/a", "s3://bucket/key?secret=1")) {
      Content content = Content.fromParts(Part.fromUri(uri, "image/png"));
      assertThrows(IllegalArgumentException.class, () -> BedrockBaseLM.buildMessagesFromContents(List.of(content)));
    }
  }

  @Test
  public void getBearerToken_prefersExistingCompatibilityOrder() {
    Map<String, String> environment = new HashMap<>();
    environment.put("AWS_BEARER_TOKEN_BEDROCK", "aws-token");
    environment.put("BEDROCK_API_KEY", "fmis-token");

    assertThat(BedrockBaseLM.getBearerToken(environment)).isEqualTo("fmis-token");
    assertThat(BedrockBaseLM.getBearerToken(Map.of())).isNull();
  }

  @Test
  public void resolveBedrockRegion_prefersBedrockThenAwsAndDefaults() {
    assertThat(
            BedrockBaseLM.resolveBedrockRegion(
                Map.of("BEDROCK_REGION", "us-west-2", "AWS_REGION", "eu-west-1")))
        .isEqualTo(Region.US_WEST_2);
    assertThat(BedrockBaseLM.resolveBedrockRegion(Map.of("AWS_REGION", "eu-west-1")))
        .isEqualTo(Region.EU_WEST_1);
  }

  @Test
  public void buildSdkConverseRequest_preservesMessagesToolsAndToolResults() {
    JSONArray messages =
        new JSONArray()
            .put(
                new JSONObject()
                    .put("role", "user")
                    .put(
                        "content", new JSONArray().put(new JSONObject().put("text", "find a bus"))))
            .put(
                new JSONObject()
                    .put("role", "assistant")
                    .put(
                        "content",
                        new JSONArray()
                            .put(
                                new JSONObject()
                                    .put(
                                        "toolUse",
                                        new JSONObject()
                                            .put("toolUseId", "tool-1")
                                            .put("name", "search")
                                            .put("input", new JSONObject().put("from", "BLR"))))))
            .put(
                new JSONObject()
                    .put("role", "user")
                    .put(
                        "content",
                        new JSONArray()
                            .put(
                                new JSONObject()
                                    .put(
                                        "toolResult",
                                        new JSONObject()
                                            .put("toolUseId", "tool-1")
                                            .put("status", "success")
                                            .put(
                                                "content",
                                                new JSONArray()
                                                    .put(
                                                        new JSONObject()
                                                            .put(
                                                                "json",
                                                                new JSONObject()
                                                                    .put("count", 2))))))));
    JSONArray tools =
        new JSONArray()
            .put(
                new JSONObject()
                    .put(
                        "toolSpec",
                        new JSONObject()
                            .put("name", "search")
                            .put("description", "Search buses")
                            .put(
                                "inputSchema",
                                new JSONObject()
                                    .put(
                                        "json",
                                        new JSONObject()
                                            .put("type", "object")
                                            .put("properties", new JSONObject())))));

    ConverseRequest request =
        BedrockBaseLM.buildSdkConverseRequest(
            "model-id",
            new JSONArray().put(new JSONObject().put("text", "system")),
            messages,
            tools);

    assertThat(request.modelId()).isEqualTo("model-id");
    assertThat(request.additionalModelRequestFields()).isNull();
    assertThat(request.messages()).hasSize(3);
    assertThat(request.messages().get(1).content().get(0).toolUse().name()).isEqualTo("search");
    assertThat(request.messages().get(2).content().get(0).toolResult().toolUseId())
        .isEqualTo("tool-1");
    assertThat(request.toolConfig().tools()).hasSize(1);
    assertThat(request.system().get(0).text()).isEqualTo("system");
  }

  @Test
  public void buildSdkConverseRequest_leavesLunaEffortToApplication() {
    ConverseRequest request =
        BedrockBaseLM.buildSdkConverseRequest(
            "global.openai.gpt-5.6-luna", new JSONArray(), new JSONArray(), null);

    assertThat(request.additionalModelRequestFields()).isNull();
  }

  @Test
  public void sdkConverseResponseToJson_preservesToolCallAndUsage() {
    Message message =
        Message.builder()
            .role("assistant")
            .content(
                ContentBlock.fromText("checking"),
                ContentBlock.fromToolUse(
                    ToolUseBlock.builder()
                        .toolUseId("tool-1")
                        .name("search")
                        .input(Document.fromMap(Map.of("from", Document.fromString("BLR"))))
                        .build()))
            .build();
    ConverseResponse response =
        ConverseResponse.builder()
            .output(ConverseOutput.fromMessage(message))
            .stopReason(StopReason.TOOL_USE)
            .usage(
                TokenUsage.builder()
                    .inputTokens(2)
                    .cacheReadInputTokens(10)
                    .cacheWriteInputTokens(3)
                    .outputTokens(4)
                    .totalTokens(16)
                    .build())
            .build();

    JSONObject json = BedrockBaseLM.sdkConverseResponseToJson(response);

    assertThat(json.getJSONObject("usage").getInt("totalTokens")).isEqualTo(16);
    assertThat(json.getJSONObject("usage").getInt("cacheReadInputTokens")).isEqualTo(10);
    assertThat(json.getJSONObject("usage").getInt("cacheWriteInputTokens")).isEqualTo(3);
    assertThat(BedrockBaseLM.getUsageMetadata(json).promptTokenCount()).hasValue(15);
    // Preserve the provider total rather than recalculating it from individual fields.
    assertThat(BedrockBaseLM.getUsageMetadata(json).totalTokenCount()).hasValue(16);
    assertThat(BedrockBaseLM.getUsageMetadata(json).cachedContentTokenCount()).hasValue(10);
    JSONObject toolUse =
        json.getJSONObject("output")
            .getJSONObject("message")
            .getJSONArray("content")
            .getJSONObject(1)
            .getJSONObject("toolUse");
    assertThat(toolUse.getString("name")).isEqualTo("search");
    assertThat(toolUse.getJSONObject("input").getString("from")).isEqualTo("BLR");
  }

  @Test
  public void awsSdkStreamingResponse_emitsTextToolCallAndUsage() {
    AtomicReference<ConverseStreamRequest> capturedRequest = new AtomicReference<>();
    BedrockRuntimeAsyncClient client =
        new BedrockRuntimeAsyncClient() {
          @Override
          public CompletableFuture<Void> converseStream(
              ConverseStreamRequest request, ConverseStreamResponseHandler handler) {
            capturedRequest.set(request);
            assertThat(request.additionalModelRequestFields()).isNull();
            List<ConverseStreamOutput> events =
                List.of(
                    DefaultContentBlockDelta.builder()
                        .contentBlockIndex(0)
                        .delta(ContentBlockDelta.fromText("hello"))
                        .build(),
                    DefaultContentBlockStart.builder()
                        .contentBlockIndex(1)
                        .start(
                            ContentBlockStart.fromToolUse(
                                ToolUseBlockStart.builder()
                                    .toolUseId("tool-1")
                                    .name("search")
                                    .build()))
                        .build(),
                    DefaultContentBlockDelta.builder()
                        .contentBlockIndex(1)
                        .delta(
                            ContentBlockDelta.fromToolUse(
                                ToolUseBlockDelta.builder().input("{\"from\":\"BLR\"}").build()))
                        .build(),
                    DefaultMetadata.builder()
                        .usage(
                            TokenUsage.builder()
                                .inputTokens(2)
                                .cacheReadInputTokens(5773)
                                .cacheWriteInputTokens(13)
                                .outputTokens(132)
                                .totalTokens(5920)
                                .build())
                        .build());
            handler.onEventStream(
                subscriber ->
                    subscriber.onSubscribe(
                        new org.reactivestreams.Subscription() {
                          private boolean delivered;

                          @Override
                          public void request(long count) {
                            if (delivered) {
                              return;
                            }
                            delivered = true;
                            events.forEach(subscriber::onNext);
                            subscriber.onComplete();
                            handler.complete();
                          }

                          @Override
                          public void cancel() {}
                        }));
            return CompletableFuture.completedFuture(null);
          }

          @Override
          public String serviceName() {
            return "bedrock-runtime";
          }

          @Override
          public void close() {}
        };
    BedrockBaseLM model =
        new BedrockBaseLM("global.openai.gpt-5.6-luna") {
          @Override
          BedrockRuntimeAsyncClient createBedrockRuntimeAsyncClient() {
            return client;
          }
        };

    List<LlmResponse> responses =
        model
            .createAwsSdkStreamingResponse(
                "global.openai.gpt-5.6-luna",
                new JSONArray(),
                BedrockBaseLM.buildMessagesFromContents(List.of(
                    Content.builder().role("user")
                        .parts(Part.fromText("hi"), Part.fromBytes(new byte[] {7, 8}, "image/webp"),
                            Part.fromUri("s3://example-bucket/audio.wav", "audio/wav"))
                        .build(), turn("model", call("first", "lookup"), call("second", "lookup")),
                    turn("user", result("second", "lookup"), result("first", "lookup")))),
                null)
            .toList()
            .blockingGet();

    assertThat(responses).hasSize(2);
    assertThat(capturedRequest.get().messages().get(0).content().get(1)
        .image().source().bytes().asByteArray()).isEqualTo(new byte[] {7, 8});
    assertThat(capturedRequest.get().messages().get(0).content().get(2)
        .audio().source().s3Location().uri()).isEqualTo("s3://example-bucket/audio.wav");
    assertThat(capturedRequest.get().messages().get(2).content().get(0)
        .toolResult().toolUseId()).isEqualTo("second");
    assertThat(responses.get(0).partial()).hasValue(true);
    List<Part> finalParts = responses.get(1).content().get().parts().get();
    assertThat(finalParts).hasSize(2);
    assertThat(finalParts.get(0).text()).hasValue("hello");
    assertThat(finalParts.get(1).functionCall().get().name()).hasValue("search");
    assertThat(finalParts.get(1).functionCall().get().args().get()).containsEntry("from", "BLR");
    assertThat(responses.get(1).usageMetadata().get().cachedContentTokenCount()).hasValue(5773);
    assertThat(responses.get(1).usageMetadata().get().promptTokenCount()).hasValue(5788);
    assertThat(responses.get(1).usageMetadata().get().candidatesTokenCount()).hasValue(132);
    assertThat(responses.get(1).usageMetadata().get().totalTokenCount()).hasValue(5920);
    assertThat(responses.get(1).customMetadata().get().get(0).key())
        .hasValue("bedrock.cacheWriteInputTokens");
    assertThat(responses.get(1).customMetadata().get().get(0).stringValue()).hasValue("13");
  }

  @Test
  public void nonStreamingResponse_preservesCacheWritesSeparatelyFromCacheReads() {
    BedrockBaseLM model =
        new BedrockBaseLM("test-model") {
          @Override
          public JSONObject callLLMChat(
              String model, JSONArray system, JSONArray messages, JSONArray tools) {
            return new JSONObject()
                .put(
                    "output",
                    new JSONObject()
                        .put(
                            "message",
                            new JSONObject()
                                .put(
                                    "content",
                                    new JSONArray().put(new JSONObject().put("text", "hello")))))
                .put(
                    "usage",
                    new JSONObject()
                        .put("inputTokens", 2)
                        .put("cacheWriteInputTokens", 1628)
                        .put("outputTokens", 27)
                        .put("totalTokens", 1657));
          }
        };

    LlmResponse response =
        model.generateContent(LlmRequest.builder().build(), false).blockingFirst();

    assertThat(response.usageMetadata().get().promptTokenCount()).hasValue(1630);
    assertThat(response.usageMetadata().get().cachedContentTokenCount()).isEmpty();
    assertThat(response.customMetadata().get().get(0).key())
        .hasValue("bedrock.cacheWriteInputTokens");
    assertThat(response.customMetadata().get().get(0).stringValue()).hasValue("1628");
  }

  @Test
  public void usageMetadata_cacheWriteIncludesFullPromptWithoutReportingACacheRead() {
    var metadata =
        BedrockBaseLM.getUsageMetadata(
            new JSONObject()
                .put(
                    "usage",
                    new JSONObject()
                        .put("inputTokens", 2)
                        .put("cacheReadInputTokens", 0)
                        .put("cacheWriteInputTokens", 1628)
                        .put("outputTokens", 27)
                        .put("totalTokens", 1657)));

    assertThat(metadata.promptTokenCount()).hasValue(1630);
    assertThat(metadata.candidatesTokenCount()).hasValue(27);
    assertThat(metadata.totalTokenCount()).hasValue(1657);
    assertThat(metadata.cachedContentTokenCount().orElse(0)).isEqualTo(0);
  }

  @Test
  public void usageMetadata_missingTotalIncludesCacheReadsAndWrites() {
    var metadata =
        BedrockBaseLM.getUsageMetadata(
            new JSONObject()
                .put(
                    "usage",
                    new JSONObject()
                        .put("input_tokens", 2)
                        .put("cache_read_input_tokens", 10)
                        .put("cache_write_input_tokens", 3)
                        .put("output_tokens", 4)));

    assertThat(metadata.promptTokenCount()).hasValue(15);
    assertThat(metadata.totalTokenCount()).hasValue(19);
    assertThat(metadata.cachedContentTokenCount()).hasValue(10);
  }

  @Test
  public void usageMetadata_cacheWriteOnlyStillProducesMetadata() {
    var metadata =
        BedrockBaseLM.getUsageMetadata(
            new JSONObject().put("usage", new JSONObject().put("cacheWriteInputTokens", 1628)));

    assertThat(metadata).isNotNull();
    assertThat(metadata.promptTokenCount()).hasValue(1628);
    assertThat(metadata.totalTokenCount()).hasValue(1628);
  }

  @Test
  public void usageMetadata_noCachingPreservesCounts() {
    var metadata =
        BedrockBaseLM.getUsageMetadata(
            new JSONObject()
                .put("usage", new JSONObject().put("inputTokens", 10).put("outputTokens", 4)));

    assertThat(metadata.promptTokenCount()).hasValue(10);
    assertThat(metadata.candidatesTokenCount()).hasValue(4);
    assertThat(metadata.totalTokenCount()).hasValue(14);
    assertThat(metadata.cachedContentTokenCount()).isEmpty();
  }

  @Test
  public void mapAwsException_sdkFailurePreservesCauseWithoutAssumingCredentialFailure() {
    RuntimeException mapped =
        BedrockBaseLM.mapAwsException(SdkClientException.create("IMDS unavailable"));

    assertThat(mapped).isInstanceOf(IllegalStateException.class);
    assertThat(mapped).hasMessageThat().doesNotContain("default credential chain");
    assertThat(mapped.getCause()).isInstanceOf(SdkClientException.class);
    assertThat(mapped).hasMessageThat().contains("IMDS unavailable");
  }

  @Test
  public void mapAwsException_serviceFailurePreservesHttpStatus() {
    RuntimeException mapped =
        BedrockBaseLM.mapAwsException(
            AccessDeniedException.builder().statusCode(403).message("not authorized").build());

    assertThat(mapped).isInstanceOf(LlmHttpException.class);
    assertThat(((LlmHttpException) mapped).statusCode()).isEqualTo(403);
    assertThat(mapped).hasMessageThat().contains("not authorized");
  }

  @Test
  public void contentBlockToParts_emptyContent_returnsNoParts() {
    JSONObject message = new JSONObject().put("role", "assistant").put("content", new JSONArray());

    List<Part> parts = BedrockBaseLM.ollamaContentBlockToParts(message);

    assertThat(parts).isEmpty();
  }

  @Test
  public void contentBlockToParts_redactedReasoning_createsOpaqueThoughtPart() {
    JSONObject reasoningContent = new JSONObject().put("redactedContent", "opaque-value");
    JSONObject message =
        new JSONObject()
            .put("role", "assistant")
            .put(
                "content",
                new JSONArray().put(new JSONObject().put("reasoningContent", reasoningContent)));

    List<Part> parts = BedrockBaseLM.ollamaContentBlockToParts(message);

    assertThat(parts).hasSize(1);
    Part part = parts.get(0);
    assertThat(part.text()).hasValue("");
    assertThat(part.thought()).hasValue(true);
    assertThat(part.partMetadata()).isPresent();
    assertThat(part.partMetadata().get()).containsKey("bedrockReasoningContent");
    assertThat(part.partMetadata().get().get("bedrockReasoningContent"))
        .isEqualTo(Map.of("redactedContent", "opaque-value"));
  }

  @Test
  public void contentBlockToParts_reasoningTextAndAnswer_preservesBothParts() {
    JSONObject reasoningText =
        new JSONObject().put("text", "internal reasoning").put("signature", "signature-value");
    JSONArray content =
        new JSONArray()
            .put(
                new JSONObject()
                    .put("reasoningContent", new JSONObject().put("reasoningText", reasoningText)))
            .put(new JSONObject().put("text", "final answer"));
    JSONObject message = new JSONObject().put("role", "assistant").put("content", content);

    List<Part> parts = BedrockBaseLM.ollamaContentBlockToParts(message);

    assertThat(parts).hasSize(2);
    assertThat(parts.get(0).text()).hasValue("internal reasoning");
    assertThat(parts.get(0).thought()).hasValue(true);
    assertThat(parts.get(1).text()).hasValue("final answer");
    assertThat(parts.get(1).thought()).isEmpty();
  }

  @Test
  public void reasoningContent_roundTripsBackToBedrockUnchanged() {
    JSONObject originalReasoningContent = new JSONObject().put("redactedContent", "opaque-value");
    JSONObject responseMessage =
        new JSONObject()
            .put("role", "assistant")
            .put(
                "content",
                new JSONArray()
                    .put(new JSONObject().put("reasoningContent", originalReasoningContent)));
    List<Part> parts = BedrockBaseLM.ollamaContentBlockToParts(responseMessage);
    Content adkContent = Content.builder().role("model").parts(parts).build();

    JSONObject requestMessage =
        BedrockBaseLM.contentToBedrockMessage(adkContent, new BedrockBaseLM.ToolCallIds(List.of(adkContent)));

    JSONObject roundTrippedReasoning =
        requestMessage.getJSONArray("content").getJSONObject(0).getJSONObject("reasoningContent");
    assertThat(roundTrippedReasoning.toMap()).isEqualTo(originalReasoningContent.toMap());
    assertThat(requestMessage.getString("role")).isEqualTo("assistant");
  }

  @Test
  public void reasoningContent_isNotSerializedInUserMessage() {
    JSONObject responseMessage =
        new JSONObject()
            .put("role", "assistant")
            .put(
                "content",
                new JSONArray()
                    .put(
                        new JSONObject()
                            .put(
                                "reasoningContent",
                                new JSONObject().put("redactedContent", "opaque-value"))));
    List<Part> parts = BedrockBaseLM.ollamaContentBlockToParts(responseMessage);
    Content userContent = Content.builder().role("user").parts(parts).build();

    JSONObject requestMessage =
        BedrockBaseLM.contentToBedrockMessage(userContent, new BedrockBaseLM.ToolCallIds(List.of(userContent)));

    assertThat(requestMessage.getString("role")).isEqualTo("user");
    assertThat(requestMessage.toString()).doesNotContain("reasoningContent");
    assertThat(requestMessage.getJSONArray("content")).isEmpty();
  }

  @Test
  public void buildMessagesFromContents_skipsBlankContentAndPreservesAlternatingRoles() {
    Content firstUser = Content.builder().role("user").parts(Part.fromText("first")).build();
    Content blankUser = Content.builder().role("user").parts(Part.fromText("   \n")).build();
    Content secondUser = Content.builder().role("user").parts(Part.fromText("second")).build();
    Content assistant =
        Content.builder().role("model").parts(Part.fromText("assistant answer")).build();
    Content blankFinalUser = Content.builder().role("user").parts(Part.fromText("")).build();

    JSONArray messages =
        BedrockBaseLM.buildMessagesFromContents(
            List.of(firstUser, blankUser, secondUser, assistant, blankFinalUser));

    assertThat(messages.length()).isEqualTo(3);
    assertThat(messages.getJSONObject(0).getString("role")).isEqualTo("user");
    assertThat(messages.getJSONObject(0).getJSONArray("content").length()).isEqualTo(2);
    assertThat(messages.getJSONObject(0).getJSONArray("content").getJSONObject(0).getString("text"))
        .isEqualTo("first");
    assertThat(messages.getJSONObject(0).getJSONArray("content").getJSONObject(1).getString("text"))
        .isEqualTo("second");
    assertThat(messages.getJSONObject(1).getString("role")).isEqualTo("assistant");
    assertThat(messages.getJSONObject(2).getString("role")).isEqualTo("user");
    assertThat(messages.getJSONObject(2).getJSONArray("content").getJSONObject(0).getString("text"))
        .isNotEmpty();
  }

  @Test
  public void buildMessagesFromContents_replacesUnsupportedOnlyConversation() {
    JSONObject responseMessage =
        new JSONObject()
            .put("role", "assistant")
            .put(
                "content",
                new JSONArray()
                    .put(
                        new JSONObject()
                            .put(
                                "reasoningContent",
                                new JSONObject().put("redactedContent", "opaque-value"))));
    Content unsupportedUser =
        Content.builder()
            .role("user")
            .parts(BedrockBaseLM.ollamaContentBlockToParts(responseMessage))
            .build();

    JSONArray messages = BedrockBaseLM.buildMessagesFromContents(List.of(unsupportedUser));

    assertThat(messages.length()).isEqualTo(1);
    assertThat(messages.getJSONObject(0).getString("role")).isEqualTo("user");
    assertThat(messages.getJSONObject(0).getJSONArray("content").getJSONObject(0).getString("text"))
        .isNotEmpty();
  }
}
