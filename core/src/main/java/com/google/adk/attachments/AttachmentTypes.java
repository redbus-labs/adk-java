package com.google.adk.attachments;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Shared value types used by the transport, upload and persistence adapters. */
public final class AttachmentTypes {
  private AttachmentTypes() {}

  public record ConnectionContext(
      String connectionId, String clientId, String sessionId, String appName) {
    public ConnectionContext {
      if (connectionId == null || connectionId.isBlank()) {
        throw new IllegalArgumentException("connectionId is required");
      }
    }
  }

  public record UploadMetadata(
      String attachmentSetId,
      UUID uploadId,
      String fileName,
      String mimeTypeHint,
      long totalBytes,
      int chunkBytes,
      int totalChunks,
      String checksumAlgorithm) {}

  public record BinaryChunkFrame(
      UUID uploadId, int chunkIndex, long offsetBytes, long streamSequence, byte[] bytes) {
    public BinaryChunkFrame {
      bytes = bytes == null ? new byte[0] : bytes.clone();
    }

    @Override
    public byte[] bytes() {
      return bytes.clone();
    }
  }

  public record TemporaryUpload(
      ConnectionContext connection, UploadMetadata metadata, Path path, Instant createdAt) {}

  public record CompletedAttachment(
      ConnectionContext connection,
      UploadMetadata metadata,
      TemporaryUpload temporaryUpload,
      String detectedMimeType,
      String checksum,
      long sizeBytes) {}

  public record PersistedAttachment(
      String attachmentId,
      String attachmentSetId,
      String storedName,
      String fileName,
      String mimeType,
      long sizeBytes) {}

  public record StartAck(String uploadId, String attachmentSetId, long receivedBytes) {}

  public record ChunkAck(
      String uploadId,
      String attachmentSetId,
      int chunkIndex,
      long receivedBytes,
      boolean duplicate) {}

  public record Ready(String uploadId, String attachmentSetId, PersistedAttachment attachment) {}

  public record Error(String uploadId, String code, String message) {}

  public record AttachmentSet(String attachmentSetId, List<PersistedAttachment> attachments) {
    public AttachmentSet {
      attachments = attachments == null ? List.of() : List.copyOf(attachments);
    }
  }
}
