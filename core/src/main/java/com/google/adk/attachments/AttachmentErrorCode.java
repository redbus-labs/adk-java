package com.google.adk.attachments;

/** Stable, transport-independent attachment failure codes. */
public enum AttachmentErrorCode {
  INVALID_START,
  INVALID_CHUNK,
  CHUNK_TOO_LARGE,
  FILE_TOO_LARGE,
  TOO_MANY_FILES,
  UNKNOWN_UPLOAD,
  SEQUENCE_ERROR,
  OFFSET_ERROR,
  UPLOAD_EXPIRED,
  CHECKSUM_MISMATCH,
  UNSUPPORTED_TYPE,
  INCOMPLETE_UPLOAD,
  PERSISTENCE_FAILED,
  INVALID_CHECKSUM_ALGORITHM
}
