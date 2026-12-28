package io.github.notificationengine.domain;

public record TemplateVariant(String subject, String title, String body) {
    public MessageContent toContent() {
        return new MessageContent(subject, title, body);
    }
}
