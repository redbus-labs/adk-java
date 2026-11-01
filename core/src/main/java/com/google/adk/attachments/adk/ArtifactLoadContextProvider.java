package com.google.adk.attachments.adk;

import com.google.adk.tools.ToolContext;

/** Resolves trusted application/session scope; model arguments must not provide this scope. */
@FunctionalInterface
public interface ArtifactLoadContextProvider {
  ArtifactLoadContext resolve(ToolContext toolContext);
}
