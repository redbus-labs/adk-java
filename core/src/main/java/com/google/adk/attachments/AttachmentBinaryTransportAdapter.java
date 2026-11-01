package com.google.adk.attachments;

import com.google.adk.attachments.AttachmentTypes.BinaryChunkFrame;
import com.google.adk.attachments.AttachmentTypes.ChunkAck;
import com.google.adk.attachments.AttachmentTypes.ConnectionContext;
import com.google.adk.attachments.AttachmentUploadProcessor.AttachmentUploadException;

/**
 * Small adapter for WebSocket implementations: it converts one raw binary frame into the SDK upload
 * processor call. The application remains responsible for receiving the WebSocket frame and
 * serializing the returned ACK into its control envelope.
 */
public final class AttachmentBinaryTransportAdapter {
  private final AttachmentUploadProcessor processor;
  private final AttachmentPolicy policy;

  public AttachmentBinaryTransportAdapter(
      AttachmentUploadProcessor processor, AttachmentPolicy policy) {
    this.processor = java.util.Objects.requireNonNull(processor, "processor");
    this.policy = policy == null ? AttachmentPolicy.defaults() : policy;
  }

  public ChunkAck onBinaryFrame(ConnectionContext connection, byte[] frame)
      throws AttachmentUploadException {
    final BinaryChunkFrame decoded;
    try {
      decoded = AttachmentBinaryFrameCodec.decode(frame, policy.maxChunkBytes());
    } catch (IllegalArgumentException e) {
      throw new AttachmentUploadException(
          AttachmentErrorCode.INVALID_CHUNK, "Invalid binary attachment frame", e);
    }
    return processor.append(
        connection,
        decoded.uploadId(),
        decoded.chunkIndex(),
        decoded.offsetBytes(),
        decoded.bytes());
  }
}
