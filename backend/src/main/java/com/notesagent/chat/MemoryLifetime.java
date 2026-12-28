package com.notesagent.chat;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;

/** Time changes retrieval priority only. Explicit validity is inclusive in the owner's timezone. */
final class MemoryLifetime {
    static boolean active(UserMemory.Entry row, LocalDate day) {
        if (row.superseded() || row.observedOn().isAfter(day)) return false;
        LocalDate end = row.expiresOn();
        if (end == null && "recent".equals(row.kind())) end = row.observedOn().plusDays(14);
        return end == null || !day.isAfter(end);
    }

    // Bounded rank offsets. A half-life is the age at which half the maximum offset applies.
    static double offset(UserMemory.Entry row, LocalDate day, ContextBuilder.Task task) {
        long age = Math.max(0, ChronoUnit.DAYS.between(row.observedOn(), day));
        boolean review = task == ContextBuilder.Task.REVIEW || task == ContextBuilder.Task.REFLECT;
        if ("recent".equals(row.kind())) {
            double halfLife = review ? 10 : 3;
            if (row.expiresOn() != null)
                halfLife = Math.max(halfLife, ChronoUnit.DAYS.between(row.observedOn(), row.expiresOn()) / 2.0);
            return decay(age, halfLife, review ? 3 : 7);
        }
        if ("user_confirmed".equals(row.knowledge()) || "constraint".equals(row.kind())) return 0;
        double days = switch (row.kind()) {
            case "tendency" -> 60;
            case "interest" -> 120;
            default -> 180;
        };
        return decay(age, days, "candidate".equals(row.state()) ? 5 : 3);
    }

    private static double decay(long age, double days, int bound) {
        return bound * (1 - Math.pow(0.5, age / days));
    }

    static List<UserMemory.Entry> order(List<UserMemory.Entry> rows, LocalDate day, ContextBuilder.Task task) {
        record Hit(UserMemory.Entry row, double priority) {}
        var hits = new java.util.ArrayList<Hit>();
        for (var row : rows) {
            // Keep the strongest match, including a specific date or an explicit correction.
            double age = hits.isEmpty() ? 0 : offset(row, day, task);
            double trust = "confirmed".equals(row.state()) ? 0 : 4;
            hits.add(new Hit(row, hits.size() + age + trust - task.bonus(row)));
        }
        return hits.stream().sorted(Comparator.comparingDouble(Hit::priority)).map(Hit::row).toList();
    }
}
