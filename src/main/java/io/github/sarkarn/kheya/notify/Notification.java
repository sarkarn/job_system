package io.github.sarkarn.kheya.notify;

import java.util.List;

/**
 * A message about a run.
 *
 * @param attachment optional CSV of failed records
 */
public record Notification(List<String> to, String subject, String body, Attachment attachment) {

    public record Attachment(String fileName, String contentType, byte[] content) {
    }
}
