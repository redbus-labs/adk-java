package com.google.adk.attachments;

import com.google.adk.attachments.AttachmentTypes.ConnectionContext;
import com.google.adk.attachments.AttachmentTypes.TemporaryUpload;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Instant;

/** Private filesystem implementation for bounded, incomplete attachment uploads. */
public final class FileSystemTemporaryAttachmentStore implements TemporaryAttachmentStore {
  private final Path root;
  private final Clock clock;
  private final long maxTotalBytes;

  public FileSystemTemporaryAttachmentStore(Path root) {
    this(root, Long.MAX_VALUE, Clock.systemUTC());
  }

  /** Creates a private temporary store with a process-wide byte reservation ceiling. */
  public FileSystemTemporaryAttachmentStore(Path root, long maxTotalBytes) {
    this(root, maxTotalBytes, Clock.systemUTC());
  }

  FileSystemTemporaryAttachmentStore(Path root, Clock clock) {
    this(root, Long.MAX_VALUE, clock);
  }

  FileSystemTemporaryAttachmentStore(Path root, long maxTotalBytes, Clock clock) {
    if (maxTotalBytes <= 0) throw new IllegalArgumentException("maxTotalBytes must be positive");
    this.root = root.toAbsolutePath().normalize();
    this.maxTotalBytes = maxTotalBytes;
    this.clock = clock;
    try {
      Files.createDirectories(this.root);
    } catch (IOException e) {
      throw new IllegalStateException("Unable to create temporary attachment root", e);
    }
  }

  @Override
  public synchronized TemporaryUpload create(
      ConnectionContext connection, AttachmentTypes.UploadMetadata metadata) throws IOException {
    if (currentBytes() + metadata.totalBytes() > maxTotalBytes) {
      throw new IOException("Temporary attachment storage quota exceeded");
    }
    Path directory =
        root.resolve(safe(connection.connectionId())).resolve(safe(metadata.uploadId().toString()));
    Files.createDirectories(directory);
    Path payload = directory.resolve("payload.part");
    Files.deleteIfExists(payload);
    Files.createFile(payload);
    return new TemporaryUpload(connection, metadata, payload, Instant.now(clock));
  }

  @Override
  public void append(TemporaryUpload upload, long offsetBytes, byte[] bytes) throws IOException {
    long actual = Files.size(upload.path());
    if (actual != offsetBytes) {
      throw new IOException("Temporary upload offset mismatch");
    }
    Files.write(upload.path(), bytes, StandardOpenOption.APPEND);
  }

  @Override
  public InputStream open(TemporaryUpload upload) throws IOException {
    return Files.newInputStream(upload.path(), StandardOpenOption.READ);
  }

  @Override
  public long size(TemporaryUpload upload) throws IOException {
    return Files.size(upload.path());
  }

  @Override
  public void delete(TemporaryUpload upload) {
    if (upload == null || upload.path() == null) return;
    try {
      Path directory = upload.path().getParent();
      Files.deleteIfExists(upload.path());
      if (directory != null) {
        Files.deleteIfExists(directory);
        Path connectionDirectory = directory.getParent();
        if (connectionDirectory != null) {
          Files.deleteIfExists(connectionDirectory);
        }
      }
    } catch (IOException ignored) {
      // Cleanup is best effort; callers should emit an operational metric/log.
    }
  }

  private long currentBytes() throws IOException {
    try (var paths = Files.walk(root)) {
      return paths
          .filter(Files::isRegularFile)
          .mapToLong(
              path -> {
                try {
                  return Files.size(path);
                } catch (IOException e) {
                  return 0L;
                }
              })
          .sum();
    }
  }

  private static String safe(String value) {
    return value == null ? "unknown" : value.replaceAll("[^A-Za-z0-9._-]", "_");
  }
}
