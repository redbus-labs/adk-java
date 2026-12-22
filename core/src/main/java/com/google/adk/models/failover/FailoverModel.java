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

import com.google.adk.agents.Instruction;
import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.ReadonlyContext;
import com.google.adk.models.BaseLlm;
import com.google.adk.models.LlmRequest;
import com.google.adk.utils.InstructionUtils;
import com.google.common.base.Suppliers;
import com.google.genai.types.Content;
import com.google.genai.types.GenerateContentConfig;
import com.google.genai.types.Part;
import io.reactivex.rxjava3.core.Single;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/** Immutable model entry; optional settings belong to this entry, not the shared agent. */
public final class FailoverModel {
  private final Supplier<BaseLlm> model;
  private final Instruction instruction;

  private FailoverModel(Builder builder) {
    Supplier<BaseLlm> supplier = Objects.requireNonNull(builder.model, "model supplier");
    this.model = Suppliers.memoize(() -> Objects.requireNonNull(supplier.get(), "model"))::get;
    this.instruction = builder.instruction;
  }

  public static Builder builder() {
    return new Builder();
  }

  public BaseLlm model() {
    return model.get();
  }

  public Optional<Instruction> instruction() {
    return Optional.ofNullable(instruction);
  }

  Single<LlmRequest> prepare(LlmRequest request, InvocationContext context) {
    LlmRequest.Builder builder = request.toBuilder().model(model().model());
    if (instruction == null) return Single.just(builder.build());
    Single<String> resolved;
    if (instruction instanceof Instruction.Static value) {
      resolved =
          context == null
              ? Single.just(value.instruction())
              : InstructionUtils.injectSessionState(context, value.instruction());
    } else {
      if (context == null)
        return Single.error(
            new IllegalArgumentException(
                "Dynamic model instructions require an InvocationContext"));
      resolved =
          ((Instruction.Provider) instruction).getInstruction().apply(new ReadonlyContext(context));
    }
    return resolved.map(
        text -> {
          if (request.agentInstruction().isPresent()) {
            LlmRequest.AgentInstruction location = request.agentInstruction().get();
            GenerateContentConfig config = request.config().orElseThrow();
            builder.config(
                config.toBuilder()
                    .systemInstruction(
                        replace(
                            config.systemInstruction().orElseThrow(),
                            location.configOffset(),
                            location.text(),
                            text))
                    .build());
            builder.liveConnectConfig(
                request.liveConnectConfig().toBuilder()
                    .systemInstruction(
                        replace(
                            request.liveConnectConfig().systemInstruction().orElseThrow(),
                            location.liveOffset(),
                            location.text(),
                            text))
                    .build());
          } else if (!text.isEmpty()) {
            builder.appendInstructions(List.of(text));
          }
          // A cache built from another model or instruction must not be reused for this attempt.
          return builder.agentInstruction(null).cacheMetadata(null).cacheConfig(null).build();
        });
  }

  private static Content replace(Content content, int offset, String previous, String replacement) {
    List<Part> parts = content.parts().orElseThrow();
    if (parts.size() != 1 || parts.get(0).text().isEmpty()) {
      throw new IllegalStateException(
          "Agent instruction was changed by a request processor or callback");
    }
    String text = parts.get(0).text().get();
    if (offset < 0
        || offset + previous.length() > text.length()
        || !text.regionMatches(offset, previous, 0, previous.length())) {
      throw new IllegalStateException(
          "Agent instruction was changed by a request processor or callback");
    }
    return content.toBuilder()
        .parts(
            Part.fromText(
                text.substring(0, offset)
                    + replacement
                    + text.substring(offset + previous.length())))
        .build();
  }

  public static final class Builder {
    private Supplier<BaseLlm> model;
    private Instruction instruction;

    private Builder() {}

    public Builder model(BaseLlm value) {
      Objects.requireNonNull(value, "model");
      return modelSupplier(() -> value);
    }

    public Builder modelSupplier(Supplier<BaseLlm> value) {
      model = Objects.requireNonNull(value, "model supplier");
      return this;
    }

    public Builder instruction(String value) {
      return instruction(new Instruction.Static(Objects.requireNonNull(value, "instruction")));
    }

    public Builder instruction(Instruction value) {
      instruction = Objects.requireNonNull(value, "instruction");
      return this;
    }

    public FailoverModel build() {
      return new FailoverModel(this);
    }
  }
}
