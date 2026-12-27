package com.notesagent.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.regex.Pattern;

/** Ordered whole-statement rewrites shared with the extraction service. */
final class MemoryEquivalence {
    private record Rule(String kind, Pattern pattern, String replacement) {}
    private static final Rule[] RULES = load();

    private static Rule[] load() {
        try (var stream = MemoryEquivalence.class.getResourceAsStream("/memory-equivalence.json")) {
            return new ObjectMapper().readValue(stream, Rule[].class);
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    static String key(String kind, String content) {
        String text = ContextBuilder.comparisonKey(content);
        for (var rule : RULES) {
            if (!rule.kind().equals("*") && !rule.kind().equals(kind)) continue;
            var matcher = rule.pattern().matcher(text);
            if (matcher.matches()) text = matcher.replaceFirst(rule.replacement());
        }
        return text;
    }

    private MemoryEquivalence() {}
}
