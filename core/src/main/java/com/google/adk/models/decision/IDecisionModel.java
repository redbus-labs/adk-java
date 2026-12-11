package com.google.adk.models.decision;

import com.google.genai.types.Content;
import java.util.List;

/** Interface for models capable of evaluating typed decision questions. */
public interface IDecisionModel {

  /** Evaluates criteria against string/text input, returning results. */
  List<DecisionResult> decide(String state, List<DecisionCriterion> criteria);

  /** Evaluates criteria against string/text input, returning results and token usage metadata. */
  default DecisionResponse decideWithUsage(String state, List<DecisionCriterion> criteria) {
    List<DecisionResult> results = decide(state, criteria);
    return new DecisionResponse(results, null);
  }

  /** Evaluates criteria against multimodal content (text, PDFs, images, audio, video). */
  default List<DecisionResult> decide(List<Content> contents, List<DecisionCriterion> criteria) {
    throw new UnsupportedOperationException("Multimodal decide not implemented");
  }

  /** Evaluates criteria against multimodal content, returning results and token usage metadata. */
  default DecisionResponse decideWithUsage(
      List<Content> contents, List<DecisionCriterion> criteria) {
    List<DecisionResult> results = decide(contents, criteria);
    return new DecisionResponse(results, null);
  }
}
