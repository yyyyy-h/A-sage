package com.notesagent.chat;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.UUID;

/** Equality keys for already-authorized sources. Never used to grant access. */
final class EvidenceRefs {
    private EvidenceRefs() {}

    static String key(String kind, UUID id) {
        String type = "change".equals(kind) ? "calendar" : kind;
        return UUID.nameUUIDFromBytes((type + ":" + id).getBytes(StandardCharsets.UTF_8)).toString();
    }

    static List<String> of(UserMemory.Entry entry) {
        var refs = new LinkedHashSet<String>();
        if (entry.sourceNoteId() != null) refs.add(key("note", entry.sourceNoteId()));
        if (entry.sourceMessageId() != null) refs.add(key("dialogue", entry.sourceMessageId()));
        if (entry.profileSources() != null) {
            for (var quote : entry.profileSources()) {
                var message = quote.path("messageId");
                if (!message.isMissingNode() && !message.isNull())
                    refs.add(key("dialogue", UUID.fromString(message.asText())));
            }
        }
        return List.copyOf(refs);
    }

    // Keep distinct details, but count each authorized source once per assembled context.
    static void annotate(Map<String, Object> input) {
        var seen = new LinkedHashSet<String>();
        for (String field : List.of("recent", "notes")) {
            if (!(input.get(field) instanceof List<?> rows)) continue;
            for (var value : rows) {
                if (!(value instanceof Map<?, ?> row) || row.get("id") == null) continue;
                boolean note = field.equals("notes");
                if (!note && !"you".equals(row.get("role"))) continue;
                seen.add(key(note ? "note" : "dialogue", UUID.fromString(row.get("id").toString())));
            }
        }
        for (String field : List.of("confirmedProfile", "userMemory", "recentStatus", "situation")) {
            if (!(input.get(field) instanceof List<?> rows)) continue;
            input.put(field, rows.stream().map(value -> {
                if (!(value instanceof Map<?, ?> row) || !(row.get("evidenceRefs") instanceof List<?> refs))
                    return value;
                int before = seen.size();
                refs.forEach(ref -> seen.add(ref.toString()));
                Map<Object,Object> annotated = new LinkedHashMap<>(row);
                annotated.put("additionalSourceCount", seen.size() - before);
                return annotated;
            }).toList());
        }
    }
}
