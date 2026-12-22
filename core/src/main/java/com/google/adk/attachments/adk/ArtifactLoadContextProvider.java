package com.google.adk.attachments.adk;

import com.google.adk.tools.ToolContext;

/** Supplies the application-verified owner, application/session scope and permitted artifact names.
 * Model arguments must never provide or override this scope. */
@FunctionalInterface
public interface ArtifactLoadContextProvider {
  ArtifactLoadContext resolve(ToolContext toolContext);
}
