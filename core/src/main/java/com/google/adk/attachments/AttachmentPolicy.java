package com.google.adk.attachments;

import java.time.Duration;
import java.util.Set;

/** Immutable server-side limits for a reusable attachment upload pipeline. */
public record AttachmentPolicy(
    long maxFileBytes,
    int maxFiles,
    int recommendedChunkBytes,
    int maxChunkBytes,
    Duration uploadIdleTimeout,
    Set<String> allowedMimeTypes) {

  public static final long DEFAULT_MAX_FILE_BYTES = 1L * 1024 * 1024;
  public static final int DEFAULT_MAX_FILES = 3;
  public static final int DEFAULT_RECOMMENDED_CHUNK_BYTES = 32 * 1024;
  public static final int DEFAULT_MAX_CHUNK_BYTES = 64 * 1024;
  public static final Duration DEFAULT_UPLOAD_IDLE_TIMEOUT = Duration.ofMinutes(5);
  public static final Set<String> DEFAULT_ALLOWED_MIME_TYPES =
      Set.of("image/jpeg", "image/png", "image/webp", "application/pdf");

  public AttachmentPolicy {
    if (maxFileBytes <= 0
        || maxFiles <= 0
        || recommendedChunkBytes <= 0
        || maxChunkBytes < recommendedChunkBytes
        || uploadIdleTimeout == null
        || uploadIdleTimeout.isNegative()
        || uploadIdleTimeout.isZero()) {
      throw new IllegalArgumentException("Invalid attachment policy");
    }
    allowedMimeTypes = allowedMimeTypes == null ? Set.of() : Set.copyOf(allowedMimeTypes);
  }

  public static AttachmentPolicy defaults() {
    return new AttachmentPolicy(
        DEFAULT_MAX_FILE_BYTES,
        DEFAULT_MAX_FILES,
        DEFAULT_RECOMMENDED_CHUNK_BYTES,
        DEFAULT_MAX_CHUNK_BYTES,
        DEFAULT_UPLOAD_IDLE_TIMEOUT,
        DEFAULT_ALLOWED_MIME_TYPES);
  }
}
