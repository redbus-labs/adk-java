package com.google.adk.attachments;

import com.google.adk.attachments.AttachmentTypes.BinaryChunkFrame;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.UUID;

/** Codec for the v1 RAE1 raw binary attachment chunk frame. */
public final class AttachmentBinaryFrameCodec {
  public static final int HEADER_BYTES = 48;
  public static final int MAGIC = 0x52414531; // ASCII RAE1
  public static final byte VERSION = 1;
  public static final byte FRAME_TYPE_ATTACHMENT_CHUNK = 1;

  private AttachmentBinaryFrameCodec() {}

  public static byte[] encode(BinaryChunkFrame chunk) {
    byte[] bytes = chunk.bytes();
    ByteBuffer buffer =
        ByteBuffer.allocate(HEADER_BYTES + bytes.length).order(ByteOrder.BIG_ENDIAN);
    buffer
        .putInt(MAGIC)
        .put(VERSION)
        .put(FRAME_TYPE_ATTACHMENT_CHUNK)
        .putShort((short) HEADER_BYTES)
        .putLong(chunk.uploadId().getMostSignificantBits())
        .putLong(chunk.uploadId().getLeastSignificantBits())
        .putInt(chunk.chunkIndex())
        .putLong(chunk.offsetBytes())
        .putInt(bytes.length)
        .putLong(chunk.streamSequence())
        .put(bytes);
    return buffer.array();
  }

  public static BinaryChunkFrame decode(byte[] frame, int maxChunkBytes) {
    if (frame == null
        || frame.length < HEADER_BYTES
        || frame.length > HEADER_BYTES + maxChunkBytes) {
      throw new IllegalArgumentException("Invalid attachment frame length");
    }
    ByteBuffer buffer = ByteBuffer.wrap(frame).order(ByteOrder.BIG_ENDIAN);
    if (buffer.getInt(0) != MAGIC
        || buffer.get(4) != VERSION
        || buffer.get(5) != FRAME_TYPE_ATTACHMENT_CHUNK
        || buffer.getShort(6) != HEADER_BYTES) {
      throw new IllegalArgumentException("Invalid attachment frame header");
    }
    UUID uploadId = new UUID(buffer.getLong(8), buffer.getLong(16));
    int index = buffer.getInt(24);
    long offset = buffer.getLong(28);
    int length = buffer.getInt(36);
    long sequence = buffer.getLong(40);
    if (index < 0
        || sequence != index
        || length <= 0
        || length > maxChunkBytes
        || frame.length - HEADER_BYTES != length) {
      throw new IllegalArgumentException("Invalid attachment chunk metadata");
    }
    byte[] data = new byte[length];
    buffer.position(HEADER_BYTES);
    buffer.get(data);
    return new BinaryChunkFrame(uploadId, index, offset, sequence, data);
  }
}
