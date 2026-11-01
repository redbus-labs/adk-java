package com.google.adk.attachments;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Optional;

/** Detects supported content from bytes rather than trusting client MIME declarations. */
public final class AttachmentContentDetector {
  private AttachmentContentDetector() {}

  public static Optional<String> detect(InputStream input) throws IOException {
    byte[] prefix = input.readNBytes(1024);
    if (startsWith(prefix, new byte[] {(byte) 0xff, (byte) 0xd8, (byte) 0xff})) {
      return Optional.of("image/jpeg");
    }
    if (startsWith(prefix, new byte[] {(byte) 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a})) {
      return Optional.of("image/png");
    }
    if (startsWith(prefix, new byte[] {'R', 'I', 'F', 'F'})
        && prefix.length >= 12
        && Arrays.equals(Arrays.copyOfRange(prefix, 8, 12), new byte[] {'W', 'E', 'B', 'P'})) {
      return Optional.of("image/webp");
    }
    byte[] pdf = new byte[] {'%', 'P', 'D', 'F', '-'};
    for (int i = 0; i <= prefix.length - pdf.length; i++) {
      if (Arrays.equals(Arrays.copyOfRange(prefix, i, i + pdf.length), pdf)) {
        return Optional.of("application/pdf");
      }
    }
    return Optional.empty();
  }

  private static boolean startsWith(byte[] value, byte[] prefix) {
    return value.length >= prefix.length
        && Arrays.equals(Arrays.copyOf(value, prefix.length), prefix);
  }
}
