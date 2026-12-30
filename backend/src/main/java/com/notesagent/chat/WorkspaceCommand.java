package com.notesagent.chat;

import com.notesagent.api.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** Resolve every target against the original workspace before making any changes. */
final class WorkspaceCommand {
    private WorkspaceCommand() {}

    static void validateBatch(List<WorkspaceAction> actions) {
        if (actions.size() < 2 || actions.size() > 8) throw new IllegalArgumentException();
        var additions = new HashSet<String>();
        for (var action : actions) {
            if (action == null || action.query() || "undo".equals(action.action())) throw new IllegalArgumentException();
            action.validate();
            if (action.action().equals("taskAdd") && !additions.add(action.title().strip().toLowerCase(Locale.ROOT)))
                throw new IllegalArgumentException();
        }
    }

    static void validateEvents(List<WorkspaceAction> actions, LocalDateTime now) {
        for (var action : actions) {
            if ("eventAdd".equals(action.action())) CalendarInsert.validate(List.of(action.newEvent()), now);
        }
    }

    private record Change(WorkspaceAction action, Map<String,Object> target) {}

    enum Outcome { ANSWER, QUESTION, PROPOSAL, DRAFT, CONFIRM, APPLIED, UNDONE, UNCHANGED, FAILED }
    record Receipt(Outcome outcome, String text) {
        static Receipt verified(int count, String text) {
            return new Receipt(count > 0 ? Outcome.APPLIED : Outcome.UNCHANGED, text);
        }
    }

    static Receipt execute(JdbcTemplate sql, UUID owner, UUID turn, List<WorkspaceAction> actions) {
        if (actions.size() == 1) {
            var single = actions.getFirst();
            if (single.query()) throw new IllegalArgumentException();
            if (single.action().equals("undo")) return WorkspaceAction.undo(sql, owner, null);
        } else validateBatch(actions);
        WorkspaceAction.begin(sql, owner, turn);
        var changes = new ArrayList<Change>();
        var targets = new HashSet<UUID>();
        for (var action : actions) {
            if (action.action().equals("taskAdd") || action.action().equals("eventAdd")) {
                changes.add(new Change(action, Map.of()));
                continue;
            }
            var rows = action.matches(sql, owner);
            if (rows.size() != 1) {
                String reason = action.describeMatches(rows);
                return new Receipt(Outcome.QUESTION, actions.size() == 1 ? reason : "整组未执行。第 " + (changes.size() + 1) + " 项「"
                        + action.title() + "」" + reason);
            }
            var row = rows.getFirst();
            if (!targets.add((UUID) row.get("id"))) return new Receipt(Outcome.QUESTION, "整组未执行。请合并对同一事项的改动。");
            changes.add(new Change(action, row));
        }
        var receipts = new ArrayList<String>();
        for (var change : changes) receipts.add(change.action().apply(sql, owner, change.target()));
        int changed = verify(sql, owner, turn);
        if (changed == 0 && receipts.size() > 1) return Receipt.verified(changed, "核对后没有产生新改动。\n\n- " + String.join("\n- ", receipts));
        if (receipts.size() == 1) return Receipt.verified(changed, receipts.getFirst());
        return Receipt.verified(changed, "已执行并核对 " + receipts.size() + " 项操作，可整组撤销。\n\n- " + String.join("\n- ", receipts));
    }

    // Compare trigger receipts with actual final rows, including deletions.
    static int verify(JdbcTemplate sql, UUID owner, UUID turn) {
        int changed = sql.queryForObject("""
                select case when bool_or(c.saved is distinct from case c.entity
                        when 'workspace_tasks' then (select to_jsonb(t) from app.workspace_tasks t
                            where t.owner_id=c.owner_id and t.id=(coalesce(c.saved,c.prior)->>'id')::uuid)
                        else (select to_jsonb(e) from app.workspace_events e
                            where e.owner_id=c.owner_id and e.id=(coalesce(c.saved,c.prior)->>'id')::uuid)
                    end) then -1 else count(*) end
                    from app.chief_changes c
                    where c.owner_id=? and c.turn_id=?
                      and c.seq > coalesce(nullif(current_setting('app.chief_before',true),'')::bigint,0)
                      and c.entity in ('workspace_tasks','workspace_events')
                """, Integer.class, owner, turn);
        if (changed < 0) throw new ApiException(409, "CHIEF_VERIFY_FAILED", "操作结果与记录不一致，已回滚本次改动。");
        return changed;
    }
}
