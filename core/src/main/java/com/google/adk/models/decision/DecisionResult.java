package com.google.adk.models.decision;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.Map;

/**
 * Represents the typed answer returned by a decision model. Captures the top decision, calibrated
 * probabilities, and confidence score per the Google Gemini Decisions API specification.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class DecisionResult {
  private String criterion;
  private String type; // "choice", "noul", "score"
  private String decision;
  private Double noul; // For 'noul': calibrated P(yes) between 0.01 and 0.99
  private Double confidence; // Estimated probability (0 to 1) that top answer is right
  private Double score; // For 'score': probability-weighted average level
  private Map<String, Double> probabilities; // Probability distribution across all options/levels
  private Map<String, String> legend; // For 'score': index string -> level description

  public DecisionResult() {}

  public String getCriterion() {
    return criterion;
  }

  public void setCriterion(String criterion) {
    this.criterion = criterion;
  }

  public String getType() {
    return type;
  }

  public void setType(String type) {
    this.type = type;
  }

  public String getDecision() {
    return decision;
  }

  public void setDecision(String decision) {
    this.decision = decision;
  }

  public Double getNoul() {
    return noul;
  }

  public void setNoul(Double noul) {
    this.noul = noul;
  }

  public Double getConfidence() {
    return confidence;
  }

  public void setConfidence(Double confidence) {
    this.confidence = confidence;
  }

  public Double getScore() {
    return score;
  }

  public void setScore(Double score) {
    this.score = score;
  }

  public Map<String, Double> getProbabilities() {
    return probabilities;
  }

  public void setProbabilities(Map<String, Double> probabilities) {
    this.probabilities = probabilities;
  }

  public Map<String, String> getLegend() {
    return legend;
  }

  public void setLegend(Map<String, String> legend) {
    this.legend = legend;
  }

  /**
   * Probability of the primary outcome. For binary questions, returns {@code noul} (P(yes)). For
   * choice questions, returns the winning option's probability.
   */
  public double getProbability() {
    if (noul != null) {
      return noul;
    }
    if (confidence != null) {
      return confidence;
    }
    return 0.0;
  }

  public void setProbability(double probability) {
    if ("noul".equalsIgnoreCase(type) || (type == null && noul == null && confidence == null)) {
      this.noul = probability;
    }
    this.confidence = probability;
  }
}
