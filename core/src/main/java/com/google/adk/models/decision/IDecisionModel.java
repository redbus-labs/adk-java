package com.google.adk.models.decision;

import com.google.genai.types.Content;
import java.util.List;

/** Interface for models capable of evaluating typed decision questions. */
public interface IDecisionModel {
  /** Evaluates criteria against string/text input. */
  List<DecisionResult> decide(String state, List<DecisionCriterion> criteria);

  /** Evaluates criteria against multimodal content (text, PDFs, images, audio, video). */
  default List<DecisionResult> decide(List<Content> contents, List<DecisionCriterion> criteria) {
    throw new UnsupportedOperationException("Multimodal decide not implemented");
  }
}
