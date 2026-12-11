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

package com.google.adk.models.decision;

import java.util.Map;

/** Represents the typed answer and calibrated metrics returned for an evaluation question. */
public class DecisionResult {
  private String criterion;
  private String type; // "choice", "noul", "score"
  private String decision;
  private double probability;
  private Double noul; // For "noul" questions: calibrated P(yes) between 0.01 and 0.99
  private Double confidence; // Estimated probability (0 to 1) that the top answer is right
  private Double score; // For "score" questions: probability-weighted average level index
  private Map<String, Double>
      probabilities; // Map of calibrated probabilities across all options/levels
  private Map<String, String> legend; // For "score" questions: index -> level description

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

  public double getProbability() {
    return probability;
  }

  public void setProbability(double probability) {
    this.probability = probability;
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
}
