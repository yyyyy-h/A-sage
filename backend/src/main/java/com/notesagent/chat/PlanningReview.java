package com.notesagent.chat;

import com.notesagent.tenant.TenantAwareJdbc;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class PlanningReview {
    private PlanningReview() {}
    public record Report(String energy, List<Map<String,Object>> rules, List<Map<String,Object>> patterns,
                         List<Map<String,Object>> revisions, List<Map<String,Object>> daily) {}

    static List<Map<String,Object>> rules(org.springframework.jdbc.core.JdbcTemplate sql, UUID owner) {
        return sql.queryForList("""
                select key,value from app.planning_settings where owner_id=? and key like 'rule:%' order by key
                """, owner);
    }

    static List<String> ruleValues(List<Map<String,Object>> rules) {
        return rules.stream().map(row -> (String) row.get("value")).filter(value -> !value.isBlank())
                .distinct().limit(30).toList();
    }

    public static Report load(TenantAwareJdbc db, UUID owner, LocalDate today) {
        return db.readInTenant(owner, sql -> {
            var energy = sql.queryForList("select value from app.planning_settings where owner_id=? and key=?",
                    String.class, owner, "energy:" + today);
            var rules = rules(sql, owner);
            // Recompute from current evidence so corrections take effect immediately and old samples age out.
            var patterns = sql.queryForList("""
                with samples as (
                  select title, starts_at, outcome, actual_minutes,
                    extract(epoch from ends_at-starts_at)/60 planned,
                    case when starts_at::time < time '12:00' then '上午'
                         when starts_at::time < time '18:00' then '下午' else '晚上' end slot
                  from app.workspace_events where owner_id=? and not all_day and outcome is not null
                    and starts_at>=? and starts_at<?
                ), versions as (
                  select day,kind,snapshot->'contents'->'blocks' blocks,
                    row_number() over(partition by day,kind order by
                      case when kind='draft' then recorded_at end asc,recorded_at desc) position_in_day
                  from app.planning_history where owner_id=? and day between ? and ? and kind in ('draft','applied')
                ), changes as (
                  select d.day,
                    (select count(*) from jsonb_array_elements(d.blocks) b where b->>'kind'='task') original,
                    (select count(*) from jsonb_array_elements(a.blocks) b where b->>'kind'='task') accepted
                  from versions d join versions a on d.day=a.day
                  where d.kind='draft' and a.kind='applied' and d.position_in_day=1 and a.position_in_day=1
                ), findings as (
                  select '时段 · '||slot label, count(*) n,
                    format('%s 项已完成，%s 项未完成，%s 项推迟',count(*) filter(where outcome='done'),
                        count(*) filter(where outcome='missed'),count(*) filter(where outcome='postponed')) summary,
                    string_agg(to_char(starts_at,'MM-DD HH24:MI')||' '||left(title,30), '、' order by starts_at desc) evidence
                  from samples group by slot having count(distinct starts_at::date)>=3
                  union all
                  select '耗时 · '||title,count(*),
                    format('平均安排 %s 分钟，实际平均 %s 分钟',round(avg(planned)),round(avg(actual_minutes))),
                    string_agg(to_char(starts_at,'MM-DD')||' '||actual_minutes||' 分钟','、' order by starts_at desc)
                  from samples where outcome='done' and actual_minutes is not null group by title having count(*)>=3
                  union all
                  select '计划负荷',count(*),
                    format('初稿平均 %s 项，最终写入平均 %s 项，写入不代表完成',round(avg(original),1),round(avg(accepted),1)),
                    string_agg(day::text||' '||original||' → '||accepted,'、' order by day desc)
                  from changes having count(*)>=3
                  union all
                  select '精力 · '||s.value,count(*),
                    format('反馈中 %s 项完成，%s 项未完成或推迟',count(*) filter(where outcome='done'),
                      count(*) filter(where outcome<>'done')),
                    string_agg(distinct starts_at::date::text,'、')
                  from samples join app.planning_settings s on s.owner_id=? and s.key='energy:'||starts_at::date::text
                  group by s.value having count(distinct starts_at::date)>=3
                  union all
                  select '调整 · '||(snapshot->>'title'), count(*),'多次改动时间，原因待确认',
                    string_agg(substring(snapshot->>'before',6,11)||' → '||substring(snapshot->>'after',6,11),'、' order by recorded_at desc)
                  from app.planning_history where owner_id=? and kind='edit' and day between ? and ?
                    and snapshot->>'before' <> snapshot->>'after'
                  group by snapshot->>'title' having count(distinct day)>=3
                )
                select 'mute:'||md5(label) key,label,n,summary,left(evidence,240) evidence from findings
                where not exists(select 1 from app.planning_settings where owner_id=? and key='mute:'||md5(label))
                order by n desc,label limit 12
                """,owner,today.minusDays(29).atStartOfDay(),today.plusDays(1).atStartOfDay(),
                    owner,today.minusDays(29),today,owner,owner,today.minusDays(29),today,owner);
            var revisions = sql.queryForList("""
                select kind,count(*) n from app.planning_history where owner_id=? and day=? group by kind order by kind
                """,owner,today);
            var daily = sql.queryForList("""
                select day::text as "day", result, evidence, reflection, question, question_id as "questionId",
                  case when result is not null then 'ready'
                       when lease is not null and due>now() then 'running'
                       when attempts>=3 then 'failed'
                       when attempts>0 then 'retry' else 'pending' end status
                from app.daily_reviews where owner_id=? and day between ? and ? and not dismissed
                order by day desc
                """,owner,today.minusDays(29),today);
            return new Report(energy.isEmpty() ? "" : energy.getFirst(), rules, patterns, revisions, daily);
        });
    }
}
