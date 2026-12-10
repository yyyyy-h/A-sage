package com.notesagent.tenant;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/** Serializes a user's calendar writes so a plan can check and insert in one transaction. */
public final class CalendarWriteLock {
    private CalendarWriteLock() {}

    public static void acquire(JdbcTemplate sql, UUID owner) {
        sql.queryForList("select pg_advisory_xact_lock(hashtext('workspace-calendar'), hashtext(?))", owner.toString());
    }
}
