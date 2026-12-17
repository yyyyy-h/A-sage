package com.notesagent.chat;

import com.notesagent.chat.ChiefDayPlans.CalendarBlock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

/** Resolve event IDs against the owner's calendar, never against a model-provided title. */
public record SchedulePatch(List<Edit> changes, List<CalendarBlock> originals, List<CalendarBlock> conflicts) {
    public record Edit(String action, UUID eventId, String start, String end, String title) {}

    static SchedulePatch preview(LocalDate day, LocalDateTime now, List<Edit> input, List<CalendarBlock> calendar) {
        if (input.isEmpty() || input.size() > 12) throw new IllegalArgumentException();
        var ids = new HashSet<UUID>();
        var edits = new ArrayList<Edit>();
        var originals = new ArrayList<CalendarBlock>();
        for (Edit edit : input) {
            if (edit == null) throw new IllegalArgumentException();
            String title = edit.title();
            if ("add".equals(edit.action())) {
                if (edit.eventId() != null || title == null || title.isBlank() || title.length() > 200)
                    throw new IllegalArgumentException();
                title = title.strip();
            } else {
                if (!"move".equals(edit.action()) && !"cancel".equals(edit.action())) throw new IllegalArgumentException();
                var event = calendar.stream().filter(e -> e.id().equals(edit.eventId())).findFirst()
                        .orElseThrow(IllegalArgumentException::new);
                if (!ids.add(event.id()) || event.allDay() || event.startsAt().isBefore(now)
                        || event.endsAt().isAfter(day.plusDays(1).atStartOfDay())) throw new IllegalArgumentException();
                originals.add(event);
                title = event.title();
                if ("cancel".equals(edit.action())) {
                    if (edit.start() != null || edit.end() != null) throw new IllegalArgumentException();
                    edits.add(new Edit("cancel", event.id(), null, null, title));
                    continue;
                }
            }
            var start = parse(edit.start());
            var end = parse(edit.end());
            if (!end.isAfter(start) || day.atTime(start).isBefore(now)
                    || edits.stream().anyMatch(e -> e.start() != null && e.start().compareTo(edit.end()) < 0
                            && e.end().compareTo(edit.start()) > 0)) throw new IllegalArgumentException();
            edits.add(new Edit(edit.action(), edit.eventId(), edit.start(), edit.end(), title));
        }
        var conflicts = calendar.stream().filter(e -> !e.allDay() && !ids.contains(e.id())
                && cutoff(day, edits, e) != null).toList();
        return new SchedulePatch(edits, originals, conflicts);
    }

    private static LocalTime parse(String value) {
        if (value == null || !value.matches("([01][0-9]|2[0-3]):[0-5][0-9]")) throw new IllegalArgumentException();
        return LocalTime.parse(value);
    }

    static LocalDateTime cutoff(LocalDate day, List<Edit> edits, CalendarBlock event) {
        return edits.stream().filter(e -> e.start() != null && event.startsAt().isBefore(day.atTime(parse(e.end())))
                && event.endsAt().isAfter(day.atTime(parse(e.start()))))
                .map(e -> day.atTime(parse(e.start()))).min(LocalDateTime::compareTo).orElse(null);
    }
}
