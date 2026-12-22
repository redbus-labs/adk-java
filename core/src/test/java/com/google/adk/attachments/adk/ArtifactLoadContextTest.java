package com.google.adk.attachments.adk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import org.junit.jupiter.api.Test;

class ArtifactLoadContextTest {

  @Test
  void preloadNamesMustBeWithinTheAllowedScope() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ArtifactLoadContext(
                "APP",
                "CLIENT",
                "SESSION",
                "SET",
                Set.of("invoice.pdf"),
                Set.of("other.pdf"),
                Set.of("application/pdf"),
                true,
                "loaded"));
  }

  @Test
  void emptyAllowListDoesNotAuthorizeAnArbitraryArtifact() {
    ArtifactLoadContext context =
        new ArtifactLoadContext(
            "APP",
            "CLIENT",
            "SESSION",
            "SET",
            Set.of(),
            Set.of(),
            Set.of("application/pdf"),
            false,
            "loaded");

    assertFalse(context.permits("invoice.pdf"));
    assertFalse(context.permits(""));
  }

  @Test
  void validContextExposesOnlyTheExactAllowedNames() {
    ArtifactLoadContext context =
        new ArtifactLoadContext(
            "APP",
            "CLIENT",
            "SESSION",
            "SET",
            Set.of("invoice.pdf", "receipt.png"),
            Set.of("invoice.pdf"),
            Set.of("application/pdf", "image/png"),
            true,
            "loaded");

    assertTrue(context.shouldPreload());
    assertTrue(context.permits("invoice.pdf"));
    assertFalse(context.permits("other.pdf"));
    assertEquals("loaded", context.preloadCompletionStateKey());
  }
}
