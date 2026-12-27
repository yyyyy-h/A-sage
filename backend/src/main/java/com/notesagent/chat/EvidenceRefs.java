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
    static java.util.Set<String> annotate(Map<String, Object> input) {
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
        if (input.get("recentConversation") instanceof List<?> turns)
            for (var turn : turns)
                if (turn instanceof ChiefOfStaffChat.Turn item) seen.add(key("chief", item.id()));
        for (String field : List.of("confirmedProfile", "userMemory", "recentStatus", "situation")) {
            if (!(input.get(field) instanceof List<?> rows)) continue;
            input.put(field, rows.stream().map(value -> {
                if (!(value instanceof Map<?, ?> row) || !(row.get("evidenceRefs") instanceof List<?> refs))
                    return value;
                return counted(row, refs, seen);
            }).toList());
        }
        return seen;
    }

    private static Map<String,Object> counted(Map<?,?> row, List<?> refs, java.util.Set<String> seen) {
        var result = new LinkedHashMap<String,Object>();
        row.forEach((k,v) -> result.put(k.toString(), v));
        int before = seen.size();
        refs.forEach(ref -> seen.add(ref.toString()));
        result.put("evidenceRefs", refs);
        result.put("additionalSourceCount", seen.size() - before);
        return result;
    }

    static List<Map<String,Object>> retrieved(List<Map<String,Object>> rows, String kind,
                                               java.util.Set<String> seen) {
        synchronized (seen) {
            return rows.stream().map(row -> {
                if (row.get("evidenceRefs") instanceof List<?> refs) return counted(row, refs, seen);
                if (row.get("id") instanceof UUID id && !"memory".equals(kind))
                    return counted(row, List.of(key(kind, id)), seen);
                return row;
            }).toList();
        }
    }
}
