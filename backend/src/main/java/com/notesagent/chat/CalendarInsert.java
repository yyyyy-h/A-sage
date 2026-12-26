package com.notesagent.chat;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

record CalendarInsert(String title, String description, LocalDateTime startsAt, LocalDateTime endsAt) {
    static void validate(List<CalendarInsert> events, LocalDateTime now) {
        if (events.isEmpty() || events.size() > 50) throw new IllegalArgumentException();
        for (var e : events) {
            if (e == null || e.title == null || e.title.isBlank() || e.title.length() > 200
                    || (e.description != null && e.description.length() > 2000)
                    || e.startsAt == null || e.endsAt == null || e.startsAt.isBefore(now)
                    || !e.endsAt.isAfter(e.startsAt) || e.endsAt.getYear() > 9999
                    || !e.startsAt.toLocalDate().equals(e.endsAt.toLocalDate())
                    || e.startsAt.getSecond() != 0 || e.endsAt.getSecond() != 0
                    || e.startsAt.getNano() != 0 || e.endsAt.getNano() != 0) throw new IllegalArgumentException();
        }
    }

    static String write(JdbcTemplate sql, UUID owner, List<CalendarInsert> events) {
        int added = 0;
        var lines = new StringBuilder();
        for (var e : events) {
            var overlaps = sql.queryForList("""
                    select title=? and starts_at=? and ends_at=? as duplicate
                    from app.workspace_events where owner_id=? and starts_at < ? and ends_at > ? and not all_day
                    """, Boolean.class, e.title.strip(), e.startsAt, e.endsAt, owner, e.endsAt, e.startsAt);
            boolean duplicate = overlaps.contains(true);
            if (!duplicate) {
                int written = sql.update("""
                        insert into app.workspace_events(id,owner_id,title,description,starts_at,ends_at,all_day)
                        values (?,?,?,?,?,?,false)
                        """, UUID.randomUUID(), owner, e.title.strip(), e.description == null ? "" : e.description,
                        e.startsAt, e.endsAt);
                if (written != 1) throw new IllegalStateException("Unexpected calendar insert count");
                added++;
            }
            lines.append("\n- ").append(e.startsAt.toLocalDate()).append(" ").append(e.startsAt.toLocalTime())
                    .append("–").append(e.endsAt.toLocalTime()).append(" ").append(e.title.strip());
            if (duplicate) lines.append("（已存在，跳过）");
            else if (!overlaps.isEmpty()) lines.append("（时间重叠，已保留原日程）");
        }
        return "日历新增 " + added + " 项，跳过重复 " + (events.size() - added) + " 项。\n" + lines;
    }
}
