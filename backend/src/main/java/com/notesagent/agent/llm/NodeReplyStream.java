package com.notesagent.agent.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** Reads the Python node Agent's progress, public reply fragments and validated result. */
public final class NodeReplyStream {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern TOOL_RESULT = Pattern.compile(
            "(web_search|search_notes|read_notes|search_library|read_library|search_context|lookup_prerequisite)"
                    + ":(ok|empty|timeout|error):[0-9]{1,5}");

    public record LivePreview(Consumer<String> answer, Consumer<String> reasoning) implements Consumer<String> {
        @Override public void accept(String text) { answer.accept(text); }
    }

    private NodeReplyStream() {}

    public static JsonNode read(InputStream input, Consumer<String> progress, Consumer<String> preview)
            throws IOException {
        try (var lines = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
            for (String line; (line = lines.readLine()) != null;) {
                JsonNode event = MAPPER.readTree(line);
                if (event.has("error")) throw new IOException("Node Agent failed");
                if (event.path("result").isObject()) return event.path("result");
                if (preview instanceof LivePreview live && event.path("reasoning").isTextual())
                    live.reasoning().accept(event.path("reasoning").textValue());
                if (preview != null && event.path("delta").isTextual()) preview.accept(event.path("delta").textValue());
                if (preview != null && event.path("reset").asBoolean()) preview.accept(null);
                String stage = event.path("stage").asText();
                switch (stage) {
                    case "planner", "profile_recall", "node", "compression", "web_search", "search_notes", "read_notes",
                            "search_library", "read_library",
                            "search_context", "lookup_prerequisite" -> progress.accept(stage);
                    default -> {
                        if (TOOL_RESULT.matcher(stage).matches() || stage.matches("context:[0-9]{1,5}:[0-9]{1,5}")
                                || stage.matches("approach:.{1,180}")) progress.accept(stage);
                    }
                }
            }
        }
        throw new IOException("Node Agent stream ended before its result");
    }
}
