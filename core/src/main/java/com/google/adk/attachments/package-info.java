/**
 * Reusable, transport-independent attachment upload capability.
 *
 * <p>Applications map their JSON control envelope and WebSocket callbacks to {@link
 * com.google.adk.attachments.AttachmentUploadProcessor}. Raw binary frames can be decoded with
 * {@link com.google.adk.attachments.AttachmentBinaryFrameCodec}. The processor writes incomplete
 * uploads to a {@link com.google.adk.attachments.TemporaryAttachmentStore}, verifies them
 * incrementally, and hands completed files to a {@link
 * com.google.adk.attachments.CompletedAttachmentPersister}.
 */
package com.google.adk.attachments;
