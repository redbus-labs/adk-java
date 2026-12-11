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

import java.util.List;
import java.util.Map;

/**
 * Represents an evaluation criterion or question definition for the Decisions API. Supports
 * "choice" (categorical), "noul" (binary yes/no), and "score" (ordered rubric levels).
 */
public class DecisionCriterion {
  private String name;
  private String description;
  private String type; // "choice", "noul" (or "boolean"), "score" (or "level")
  private Double weight;
  private Double threshold;

  // For "choice" questions: option key -> description (2 to 255 options)
  private Map<String, String> choices;

  // For "score" questions: ordered level descriptions from lowest to highest (2 to 255 levels)
  private List<String> scoreLevels;

  // For "noul" questions: optional definitions of what true and false mean
  private String trueDescription;
  private String falseDescription;

  public DecisionCriterion() {}

  public static Builder builder() {
    return new Builder();
  }

  public String getName() {
    return name;
  }

  public void setName(String name) {
    this.name = name;
  }

  public String getDescription() {
    return description;
  }

  public void setDescription(String description) {
    this.description = description;
  }

  public String getType() {
    return type;
  }

  public void setType(String type) {
    this.type = type;
  }

  public Double getWeight() {
    return weight;
  }

  public void setWeight(Double weight) {
    this.weight = weight;
  }

  public Double getThreshold() {
    return threshold;
  }

  public void setThreshold(Double threshold) {
    this.threshold = threshold;
  }

  public Map<String, String> getChoices() {
    return choices;
  }

  public void setChoices(Map<String, String> choices) {
    this.choices = choices;
  }

  public List<String> getScoreLevels() {
    return scoreLevels;
  }

  public void setScoreLevels(List<String> scoreLevels) {
    this.scoreLevels = scoreLevels;
  }

  public String getTrueDescription() {
    return trueDescription;
  }

  public void setTrueDescription(String trueDescription) {
    this.trueDescription = trueDescription;
  }

  public String getFalseDescription() {
    return falseDescription;
  }

  public void setFalseDescription(String falseDescription) {
    this.falseDescription = falseDescription;
  }

  public static class Builder {
    private final DecisionCriterion criterion = new DecisionCriterion();

    public Builder name(String name) {
      criterion.setName(name);
      return this;
    }

    public Builder description(String description) {
      criterion.setDescription(description);
      return this;
    }

    public Builder type(String type) {
      criterion.setType(type);
      return this;
    }

    public Builder weight(Double weight) {
      criterion.setWeight(weight);
      return this;
    }

    public Builder threshold(Double threshold) {
      criterion.setThreshold(threshold);
      return this;
    }

    public Builder choices(Map<String, String> choices) {
      criterion.setChoices(choices);
      return this;
    }

    public Builder scoreLevels(List<String> scoreLevels) {
      criterion.setScoreLevels(scoreLevels);
      return this;
    }

    public Builder trueDescription(String trueDescription) {
      criterion.setTrueDescription(trueDescription);
      return this;
    }

    public Builder falseDescription(String falseDescription) {
      criterion.setFalseDescription(falseDescription);
      return this;
    }

    public DecisionCriterion build() {
      return criterion;
    }
  }
}
