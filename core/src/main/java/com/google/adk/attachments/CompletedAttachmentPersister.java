package com.google.adk.attachments;

import com.google.adk.attachments.AttachmentTypes.CompletedAttachment;
import com.google.adk.attachments.AttachmentTypes.PersistedAttachment;

/** Application-provided bridge from a verified temporary upload to durable artifact storage. */
@FunctionalInterface
public interface CompletedAttachmentPersister {
  PersistedAttachment persist(CompletedAttachment attachment) throws Exception;
}
