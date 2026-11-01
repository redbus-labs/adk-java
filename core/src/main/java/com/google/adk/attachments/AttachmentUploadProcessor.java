package com.google.adk.attachments;

import com.google.adk.attachments.AttachmentTypes.AttachmentSet;
import com.google.adk.attachments.AttachmentTypes.ChunkAck;
import com.google.adk.attachments.AttachmentTypes.CompletedAttachment;
import com.google.adk.attachments.AttachmentTypes.ConnectionContext;
import com.google.adk.attachments.AttachmentTypes.PersistedAttachment;
import com.google.adk.attachments.AttachmentTypes.Ready;
import com.google.adk.attachments.AttachmentTypes.StartAck;
import com.google.adk.attachments.AttachmentTypes.TemporaryUpload;
import com.google.adk.attachments.AttachmentTypes.UploadMetadata;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Transport-independent, lossless attachment upload state machine.
 *
 * <p>The application transport maps JSON START/END and binary CHUNK frames to this class and maps
 * the returned values to its own wire responses. The processor never calls an LLM.
 */
public final class AttachmentUploadProcessor {
  private final AttachmentPolicy policy;
  private final TemporaryAttachmentStore temporaryStore;
  private final CompletedAttachmentPersister persister;
  private final Clock clock;
  private final Map<String, ConnectionUploads> connections = new ConcurrentHashMap<>();

  public AttachmentUploadProcessor(
      AttachmentPolicy policy,
      TemporaryAttachmentStore temporaryStore,
      CompletedAttachmentPersister persister) {
    this(policy, temporaryStore, persister, Clock.systemUTC());
  }

  AttachmentUploadProcessor(
      AttachmentPolicy policy,
      TemporaryAttachmentStore temporaryStore,
      CompletedAttachmentPersister persister,
      Clock clock) {
    this.policy = policy == null ? AttachmentPolicy.defaults() : policy;
    this.temporaryStore = require(temporaryStore, "temporaryStore");
    this.persister = require(persister, "persister");
    this.clock = require(clock, "clock");
  }

  public StartAck start(ConnectionContext connection, UploadMetadata metadata)
      throws AttachmentUploadException {
    validateStart(metadata);
    ConnectionUploads uploads =
        connections.computeIfAbsent(connection.connectionId(), ignored -> new ConnectionUploads());
    synchronized (uploads) {
      cleanupExpiredLocked(uploads);
      if (uploads.active.containsKey(metadata.uploadId())
          || uploads.completed.containsKey(metadata.uploadId())) {
        throw error(AttachmentErrorCode.INVALID_START, "uploadId is already in use");
      }
      long filesInSet = countForSet(uploads, metadata.attachmentSetId());
      if (filesInSet >= policy.maxFiles()) {
        throw error(AttachmentErrorCode.TOO_MANY_FILES, "Maximum attachment count exceeded");
      }
      try {
        TemporaryUpload temporary = temporaryStore.create(connection, metadata);
        uploads.active.put(metadata.uploadId(), new UploadState(temporary));
        return new StartAck(metadata.uploadId().toString(), metadata.attachmentSetId(), 0L);
      } catch (IOException e) {
        throw new AttachmentUploadException(
            AttachmentErrorCode.INVALID_START, "Unable to create temporary upload", e);
      }
    }
  }

  public ChunkAck append(
      ConnectionContext connection, UUID uploadId, int chunkIndex, long offsetBytes, byte[] bytes)
      throws AttachmentUploadException {
    if (bytes == null || bytes.length == 0) {
      throw error(AttachmentErrorCode.INVALID_CHUNK, "Chunk is empty");
    }
    if (bytes.length > policy.maxChunkBytes()) {
      throw error(AttachmentErrorCode.CHUNK_TOO_LARGE, "Chunk exceeds configured limit");
    }
    ConnectionUploads uploads = requireConnection(connection);
    UploadState upload = uploads.active.get(uploadId);
    if (upload == null) {
      throw error(AttachmentErrorCode.UNKNOWN_UPLOAD, "Unknown uploadId");
    }
    if (!sameScope(connection, upload.temporary.connection())) {
      throw error(AttachmentErrorCode.UNKNOWN_UPLOAD, "Upload is not owned by this session");
    }

    synchronized (upload) {
      upload.lastActivity = Instant.now(clock);
      String chunkDigest = digest(bytes);
      if (chunkIndex < upload.nextChunkIndex) {
        String previousDigest = upload.chunkDigests.get(chunkIndex);
        if (chunkDigest.equals(previousDigest)) {
          return new ChunkAck(
              uploadId.toString(),
              upload.temporary.metadata().attachmentSetId(),
              chunkIndex,
              upload.receivedBytes,
              true);
        }
        throw error(AttachmentErrorCode.SEQUENCE_ERROR, "Conflicting duplicate chunk");
      }
      if (chunkIndex != upload.nextChunkIndex) {
        throw error(AttachmentErrorCode.SEQUENCE_ERROR, "Chunks must be contiguous");
      }
      if (offsetBytes != upload.receivedBytes) {
        throw error(AttachmentErrorCode.OFFSET_ERROR, "Chunk offset does not match received bytes");
      }
      UploadMetadata metadata = upload.temporary.metadata();
      if (upload.receivedBytes + bytes.length > metadata.totalBytes()
          || upload.receivedBytes + bytes.length > policy.maxFileBytes()) {
        throw error(AttachmentErrorCode.FILE_TOO_LARGE, "Received bytes exceed configured limit");
      }
      if (chunkIndex < metadata.totalChunks() - 1 && bytes.length != metadata.chunkBytes()) {
        throw error(AttachmentErrorCode.INVALID_CHUNK, "Non-final chunk has the wrong size");
      }
      try {
        temporaryStore.append(upload.temporary, upload.receivedBytes, bytes);
        upload.checksum.update(bytes);
      } catch (IOException e) {
        throw new AttachmentUploadException(
            AttachmentErrorCode.INVALID_CHUNK, "Unable to persist chunk", e);
      }
      upload.chunkDigests.put(chunkIndex, chunkDigest);
      upload.nextChunkIndex++;
      upload.receivedBytes += bytes.length;
      return new ChunkAck(
          uploadId.toString(), metadata.attachmentSetId(), chunkIndex, upload.receivedBytes, false);
    }
  }

  public Ready complete(
      ConnectionContext connection,
      UUID uploadId,
      int totalChunks,
      long receivedBytes,
      String checksum)
      throws AttachmentUploadException {
    ConnectionUploads uploads = requireConnection(connection);
    UploadState upload = uploads.active.get(uploadId);
    if (upload == null) {
      throw error(AttachmentErrorCode.UNKNOWN_UPLOAD, "Unknown uploadId");
    }
    if (!sameScope(connection, upload.temporary.connection())) {
      throw error(AttachmentErrorCode.UNKNOWN_UPLOAD, "Upload is not owned by this session");
    }
    uploads.active.remove(uploadId);
    synchronized (upload) {
      try {
        UploadMetadata metadata = upload.temporary.metadata();
        if (upload.nextChunkIndex != totalChunks
            || upload.nextChunkIndex != metadata.totalChunks()
            || upload.receivedBytes != receivedBytes
            || upload.receivedBytes != metadata.totalBytes()) {
          throw error(AttachmentErrorCode.INCOMPLETE_UPLOAD, "Upload is incomplete");
        }
        if (temporaryStore.size(upload.temporary) != metadata.totalBytes()) {
          throw error(
              AttachmentErrorCode.INCOMPLETE_UPLOAD,
              "Temporary upload size does not match declared size");
        }
        if (checksum == null || checksum.isBlank()) {
          throw error(AttachmentErrorCode.CHECKSUM_MISMATCH, "SHA-256 checksum is required");
        }
        String actualChecksum = HexFormat.of().formatHex(upload.checksum.digest());
        if (!actualChecksum.equalsIgnoreCase(checksum.trim())) {
          throw error(AttachmentErrorCode.CHECKSUM_MISMATCH, "Attachment checksum mismatch");
        }
        String detectedMimeType;
        try (InputStream input = temporaryStore.open(upload.temporary)) {
          detectedMimeType =
              AttachmentContentDetector.detect(input)
                  .orElseThrow(
                      () ->
                          error(
                              AttachmentErrorCode.UNSUPPORTED_TYPE,
                              "Attachment content type is not supported"));
        }
        if (!policy.allowedMimeTypes().isEmpty()
            && !policy.allowedMimeTypes().contains(detectedMimeType)) {
          throw error(
              AttachmentErrorCode.UNSUPPORTED_TYPE, "Attachment content type is not allowed");
        }
        CompletedAttachment completed =
            new CompletedAttachment(
                connection,
                metadata,
                upload.temporary,
                detectedMimeType,
                actualChecksum,
                upload.receivedBytes);
        PersistedAttachment persisted = persister.persist(completed);
        if (persisted == null) {
          throw error(
              AttachmentErrorCode.PERSISTENCE_FAILED,
              "Attachment persistence returned no reference");
        }
        uploads.completed.put(persisted.attachmentId(), persisted);
        temporaryStore.delete(upload.temporary);
        return new Ready(uploadId.toString(), metadata.attachmentSetId(), persisted);
      } catch (AttachmentUploadException e) {
        temporaryStore.delete(upload.temporary);
        throw e;
      } catch (Exception e) {
        temporaryStore.delete(upload.temporary);
        throw new AttachmentUploadException(
            AttachmentErrorCode.PERSISTENCE_FAILED, "Unable to persist completed attachment", e);
      }
    }
  }

  public AttachmentSet resolveReady(
      ConnectionContext connection, String attachmentSetId, List<String> attachmentIds)
      throws AttachmentUploadException {
    if (attachmentIds == null || attachmentIds.isEmpty()) {
      return new AttachmentSet(attachmentSetId, List.of());
    }
    if (attachmentSetId == null || attachmentSetId.isBlank()) {
      throw error(AttachmentErrorCode.UNKNOWN_UPLOAD, "attachmentSetId is required");
    }
    ConnectionUploads uploads = requireConnection(connection);
    List<PersistedAttachment> resolved = new ArrayList<>(attachmentIds.size());
    synchronized (uploads) {
      for (String attachmentId : attachmentIds) {
        PersistedAttachment attachment = uploads.completed.get(attachmentId);
        if (attachment == null || !attachmentSetId.equals(attachment.attachmentSetId())) {
          throw error(
              AttachmentErrorCode.UNKNOWN_UPLOAD,
              "Attachment is not ready for this connection and set");
        }
        resolved.add(attachment);
      }
    }
    return new AttachmentSet(attachmentSetId, resolved);
  }

  public void abort(ConnectionContext connection, UUID uploadId) {
    ConnectionUploads uploads = connections.get(connection.connectionId());
    if (uploads == null) return;
    UploadState upload;
    synchronized (uploads) {
      upload = uploads.active.remove(uploadId);
    }
    if (upload != null) temporaryStore.delete(upload.temporary);
  }

  public void abortConnection(ConnectionContext connection) {
    ConnectionUploads uploads = connections.remove(connection.connectionId());
    if (uploads == null) return;
    synchronized (uploads) {
      uploads.active.values().forEach(upload -> temporaryStore.delete(upload.temporary));
      uploads.active.clear();
      uploads.completed.clear();
    }
  }

  public void cleanupExpired() {
    connections
        .values()
        .forEach(
            uploads -> {
              synchronized (uploads) {
                cleanupExpiredLocked(uploads);
              }
            });
  }

  private void validateStart(UploadMetadata metadata) throws AttachmentUploadException {
    if (metadata == null
        || blank(metadata.attachmentSetId())
        || metadata.uploadId() == null
        || metadata.totalBytes() <= 0
        || metadata.totalBytes() > policy.maxFileBytes()
        || metadata.chunkBytes() <= 0
        || metadata.chunkBytes() > policy.maxChunkBytes()) {
      throw error(AttachmentErrorCode.INVALID_START, "Invalid attachment start metadata");
    }
    long expectedChunks =
        (metadata.totalBytes() + metadata.chunkBytes() - 1) / metadata.chunkBytes();
    if (metadata.totalChunks() != expectedChunks) {
      throw error(AttachmentErrorCode.INVALID_START, "totalChunks does not match totalBytes");
    }
    if (metadata.checksumAlgorithm() != null
        && !metadata.checksumAlgorithm().isBlank()
        && !"SHA-256".equalsIgnoreCase(metadata.checksumAlgorithm().trim())) {
      throw error(AttachmentErrorCode.INVALID_CHECKSUM_ALGORITHM, "Only SHA-256 is supported");
    }
  }

  private long countForSet(ConnectionUploads uploads, String attachmentSetId) {
    return uploads.active.values().stream()
            .filter(u -> attachmentSetId.equals(u.temporary.metadata().attachmentSetId()))
            .count()
        + uploads.completed.values().stream()
            .filter(a -> attachmentSetId.equals(a.attachmentSetId()))
            .count();
  }

  private ConnectionUploads requireConnection(ConnectionContext connection)
      throws AttachmentUploadException {
    ConnectionUploads uploads = connections.get(connection.connectionId());
    if (uploads == null) {
      throw error(AttachmentErrorCode.UNKNOWN_UPLOAD, "Unknown attachment connection");
    }
    synchronized (uploads) {
      cleanupExpiredLocked(uploads);
    }
    return uploads;
  }

  private void cleanupExpiredLocked(ConnectionUploads uploads) {
    Instant cutoff = Instant.now(clock).minus(policy.uploadIdleTimeout());
    List<UploadState> expired =
        uploads.active.values().stream().filter(u -> u.lastActivity.isBefore(cutoff)).toList();
    expired.forEach(
        upload -> {
          uploads.active.remove(upload.temporary.metadata().uploadId());
          temporaryStore.delete(upload.temporary);
        });
  }

  private static String digest(byte[] bytes) throws AttachmentUploadException {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new AttachmentUploadException(
          AttachmentErrorCode.INVALID_CHECKSUM_ALGORITHM, "SHA-256 is unavailable", e);
    }
  }

  private static boolean blank(String value) {
    return value == null || value.isBlank();
  }

  private static boolean sameScope(ConnectionContext left, ConnectionContext right) {
    return left != null
        && right != null
        && java.util.Objects.equals(left.connectionId(), right.connectionId())
        && java.util.Objects.equals(left.clientId(), right.clientId())
        && java.util.Objects.equals(left.sessionId(), right.sessionId())
        && java.util.Objects.equals(left.appName(), right.appName());
  }

  private static <T> T require(T value, String name) {
    if (value == null) throw new NullPointerException(name);
    return value;
  }

  private static AttachmentUploadException error(AttachmentErrorCode code, String message) {
    return new AttachmentUploadException(code, message);
  }

  private static final class ConnectionUploads {
    private final Map<UUID, UploadState> active = new HashMap<>();
    private final Map<String, PersistedAttachment> completed = new HashMap<>();
  }

  private static final class UploadState {
    private final TemporaryUpload temporary;
    private final MessageDigest checksum;
    private final Map<Integer, String> chunkDigests = new HashMap<>();
    private int nextChunkIndex;
    private long receivedBytes;
    private Instant lastActivity;

    private UploadState(TemporaryUpload temporary) {
      this.temporary = temporary;
      try {
        this.checksum = MessageDigest.getInstance("SHA-256");
      } catch (NoSuchAlgorithmException e) {
        throw new IllegalStateException("SHA-256 is unavailable", e);
      }
      this.lastActivity = temporary.createdAt();
    }
  }

  public static final class AttachmentUploadException extends Exception {
    private final AttachmentErrorCode code;

    public AttachmentUploadException(AttachmentErrorCode code, String message) {
      super(message);
      this.code = code;
    }

    public AttachmentUploadException(AttachmentErrorCode code, String message, Throwable cause) {
      super(message, cause);
      this.code = code;
    }

    public AttachmentErrorCode code() {
      return code;
    }
  }
}
