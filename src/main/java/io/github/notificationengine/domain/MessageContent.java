package io.github.notificationengine.domain;

/**
 * Channel-specific rendered content. Email uses subject + body, push uses title + body,
 * SMS uses body only.
 */
public record MessageContent(String subject, String title, String body) {
}
