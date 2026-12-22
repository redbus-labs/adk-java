package com.google.adk.attachments;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.google.adk.attachments.AttachmentTypes.BinaryChunkFrame;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AttachmentBinaryFrameCodecTest {
  @Test
  void roundTripsTheV1BinaryChunkHeaderAndBytes() {
    UUID uploadId = UUID.randomUUID();
    BinaryChunkFrame source = new BinaryChunkFrame(uploadId, 2, 65_536, 2, new byte[] {1, 2, 3, 4});

    BinaryChunkFrame decoded =
        AttachmentBinaryFrameCodec.decode(AttachmentBinaryFrameCodec.encode(source), 64 * 1024);

    assertEquals(uploadId, decoded.uploadId());
    assertEquals(2, decoded.chunkIndex());
    assertEquals(65_536, decoded.offsetBytes());
    assertEquals(2, decoded.streamSequence());
    assertArrayEquals(new byte[] {1, 2, 3, 4}, decoded.bytes());
  }

  @Test
  void rejectsFramesWithAConflictingPayloadLength() {
    byte[] frame =
        AttachmentBinaryFrameCodec.encode(
            new BinaryChunkFrame(UUID.randomUUID(), 0, 0, 0, new byte[] {1, 2}));
    frame[39] = 3;

    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalArgumentException.class, () -> AttachmentBinaryFrameCodec.decode(frame, 64 * 1024));
  }
}
