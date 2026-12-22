package com.google.adk.attachments.adk;

import java.util.Set;

/** Trusted application-supplied artifact scope; the model must not choose these values. */
public record ArtifactLoadContext(
    String appName,
    String artifactOwnerId,
    String sessionId,
    String attachmentSetId,
    Set<String> allowedArtifactNames,
    Set<String> preloadArtifactNames,
    Set<String> allowedMimeTypes,
    boolean allowReload,
    String preloadCompletionStateKey) {
  /** Backward-compatible constructor for contexts without deterministic preloading. */
  public ArtifactLoadContext(
      String appName,
      String artifactOwnerId,
      String sessionId,
      String attachmentSetId,
      Set<String> allowedArtifactNames,
      Set<String> allowedMimeTypes,
      boolean allowReload) {
    this(
        appName,
        artifactOwnerId,
        sessionId,
        attachmentSetId,
        allowedArtifactNames,
        Set.of(),
        allowedMimeTypes,
        allowReload,
        "");
  }

  public ArtifactLoadContext {
    allowedArtifactNames =
        allowedArtifactNames == null ? Set.of() : Set.copyOf(allowedArtifactNames);
    preloadArtifactNames =
        preloadArtifactNames == null ? Set.of() : Set.copyOf(preloadArtifactNames);
    allowedMimeTypes = allowedMimeTypes == null ? Set.of() : Set.copyOf(allowedMimeTypes);
    preloadCompletionStateKey =
        preloadCompletionStateKey == null ? "" : preloadCompletionStateKey.trim();
    validateNames(allowedArtifactNames, "allowedArtifactNames");
    validateNames(preloadArtifactNames, "preloadArtifactNames");
    if (!allowedArtifactNames.containsAll(preloadArtifactNames)) {
      throw new IllegalArgumentException(
          "preloadArtifactNames must be a subset of allowedArtifactNames");
    }
  }

  public boolean permits(String artifactName) {
    return artifactName != null
        && !artifactName.isBlank()
        && allowedArtifactNames.contains(artifactName);
  }

  public boolean shouldPreload() {
    return !preloadArtifactNames.isEmpty();
  }

  private static void validateNames(Set<String> names, String fieldName) {
    for (String name : names) {
      if (name == null || name.isBlank()) {
        throw new IllegalArgumentException(fieldName + " cannot contain blank names");
      }
    }
  }
}
