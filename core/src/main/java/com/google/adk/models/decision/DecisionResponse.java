package com.google.adk.models.decision;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Encapsulates the complete response from a decision evaluation, including typed results for all
 * evaluated questions and token usage metadata.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class DecisionResponse {
  private final List<DecisionResult> results;
  private final Map<String, DecisionResult> resultsMap;
  private final GenerateContentResponseUsageMetadata usageMetadata;

  public DecisionResponse(
      List<DecisionResult> results, GenerateContentResponseUsageMetadata usageMetadata) {
    this.results = results != null ? results : Collections.emptyList();
    this.resultsMap = new HashMap<>();
    for (DecisionResult r : this.results) {
      if (r.getCriterion() != null) {
        this.resultsMap.put(r.getCriterion(), r);
      }
    }
    this.usageMetadata = usageMetadata;
  }

  public List<DecisionResult> getResults() {
    return results;
  }

  public Map<String, DecisionResult> getResultsMap() {
    return resultsMap;
  }

  public Optional<DecisionResult> getResult(String criterionName) {
    return Optional.ofNullable(resultsMap.get(criterionName));
  }

  public Optional<GenerateContentResponseUsageMetadata> getUsageMetadata() {
    return Optional.ofNullable(usageMetadata);
  }
}
