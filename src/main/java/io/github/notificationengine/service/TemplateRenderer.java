package io.github.notificationengine.service;

import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Minimal, logic-less placeholder renderer. It intentionally supports only {{ variable }}
 * substitution (no expressions, loops or method calls), which keeps rendering deterministic
 * and free of template-injection risk.
 */
@Component
public class TemplateRenderer {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*([a-zA-Z0-9_.-]+)\\s*}}");

    public Set<String> placeholders(String template) {
        Set<String> names = new LinkedHashSet<>();
        if (template == null) {
            return names;
        }
        Matcher matcher = PLACEHOLDER.matcher(template);
        while (matcher.find()) {
            names.add(matcher.group(1));
        }
        return names;
    }

    public String render(String template, Map<String, String> variables) {
        if (template == null) {
            return null;
        }
        Map<String, String> safeVariables = variables == null ? Map.of() : variables;
        Matcher matcher = PLACEHOLDER.matcher(template);
        StringBuilder rendered = new StringBuilder();
        while (matcher.find()) {
            String name = matcher.group(1);
            if (!safeVariables.containsKey(name) || safeVariables.get(name) == null) {
                throw new IllegalArgumentException("Missing template variable: " + name);
            }
            matcher.appendReplacement(rendered, Matcher.quoteReplacement(safeVariables.get(name)));
        }
        matcher.appendTail(rendered);
        return rendered.toString();
    }
}
