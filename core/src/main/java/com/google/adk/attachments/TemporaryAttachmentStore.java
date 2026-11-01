package com.google.adk.attachments;

import com.google.adk.attachments.AttachmentTypes.ConnectionContext;
import com.google.adk.attachments.AttachmentTypes.TemporaryUpload;
import java.io.IOException;
import java.io.InputStream;

/** Storage for incomplete uploads. Implementations must keep data private until persistence. */
public interface TemporaryAttachmentStore {
  TemporaryUpload create(ConnectionContext connection, AttachmentTypes.UploadMetadata metadata)
      throws IOException;

  void append(TemporaryUpload upload, long offsetBytes, byte[] bytes) throws IOException;

  InputStream open(TemporaryUpload upload) throws IOException;

  long size(TemporaryUpload upload) throws IOException;

  void delete(TemporaryUpload upload);
}
