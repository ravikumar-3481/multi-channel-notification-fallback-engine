package io.github.notificationengine.service;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TemplateRendererTest {

    private final TemplateRenderer renderer = new TemplateRenderer();

    @Test
    void extractsDistinctPlaceholdersInOrderOfFirstAppearance() {
        String template = "Hi {{ name }}, code {{code}} for {{purpose}}. Again: {{ name }}. Dotted {{user.name}} and dashed {{x-y}}.";

        assertThat(renderer.placeholders(template))
                .containsExactly("name", "code", "purpose", "user.name", "x-y");
    }

    @Test
    void ignoresNonPlaceholderBraces() {
        assertThat(renderer.placeholders("Plain text {not a var} {{}} {{ spaced out }} {{a b}}")).isEmpty();
        assertThat(renderer.placeholders(null)).isEmpty();
    }

    @Test
    void rendersAllOccurrencesWithoutInterpretingReplacementCharacters() {
        Map<String, String> variables = new LinkedHashMap<>();
        variables.put("name", "Asha");
        variables.put("code", "$100\\o/");

        String rendered = renderer.render("Hi {{name}}! {{code}} is your code, {{name}}.", variables);

        assertThat(rendered).isEqualTo("Hi Asha! $100\\o/ is your code, Asha.");
    }

    @Test
    void treatsRenderedValuesAsTextNotTemplates() {
        String rendered = renderer.render("Value: {{value}}", Map.of("value", "{{other}}"));

        assertThat(rendered).isEqualTo("Value: {{other}}");
    }

    @Test
    void failsFastWhenVariableIsMissingOrNull() {
        assertThatThrownBy(() -> renderer.render("Hi {{name}}", Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("name");

        Map<String, String> withNull = new LinkedHashMap<>();
        withNull.put("name", null);
        assertThatThrownBy(() -> renderer.render("Hi {{name}}", withNull))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("name");

        assertThatThrownBy(() -> renderer.render("Hi {{name}}", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("name");
    }
}
