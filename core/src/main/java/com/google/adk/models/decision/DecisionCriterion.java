package com.google.adk.models.decision;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Map;

/**
 * Represents a single decision criterion (question) evaluated by a decision model. Supports the
 * three official question types of the Google Gemini Decisions API:
 *
 * <ul>
 *   <li><b>choice:</b> Pick one option from a fixed list (2 to 255 options).
 *   <li><b>noul:</b> Binary yes/no statement check with calibrated probability.
 *   <li><b>score:</b> Rate input across ordered rubric levels (2 to 255 levels).
 * </ul>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class DecisionCriterion {
  private String name;
  private String instructions;
  private String type; // "choice", "noul", "score"
  private Double weight;

  // For 'choice' questions: map of option_id -> description (2 to 255 options)
  private Map<String, String> choices;

  // For 'score' questions: ordered list of level descriptions from lowest to highest
  @JsonProperty("score_levels")
  private List<String> scoreLevels;

  // For 'noul' questions: optional definitions of what true and false mean
  @JsonProperty("true_description")
  private String trueDescription;

  @JsonProperty("false_description")
  private String falseDescription;

  public DecisionCriterion() {}

  public String getName() {
    return name;
  }

  public void setName(String name) {
    this.name = name;
  }

  public String getInstructions() {
    return instructions;
  }

  public void setInstructions(String instructions) {
    this.instructions = instructions;
  }

  /** Alias for instructions to maintain backward compatibility. */
  public String getDescription() {
    return instructions;
  }

  /** Alias for instructions to maintain backward compatibility. */
  public void setDescription(String description) {
    this.instructions = description;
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

  public static Builder builder() {
    return new Builder();
  }

  public static class Builder {
    private final DecisionCriterion criterion = new DecisionCriterion();

    public Builder name(String name) {
      criterion.setName(name);
      return this;
    }

    public Builder instructions(String instructions) {
      criterion.setInstructions(instructions);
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
