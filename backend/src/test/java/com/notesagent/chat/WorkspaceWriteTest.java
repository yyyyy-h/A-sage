package com.notesagent.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;

import static com.notesagent.chat.WorkspaceWrite.Decision.*;
import static org.junit.jupiter.api.Assertions.*;

class WorkspaceWriteTest {
    private final LocalDateTime now = LocalDateTime.parse("2026-12-26T09:00");

    @Test void insertRequiresExactDateTimeAndTitle() {
        var event = new CalendarInsert("例会", null, now.plusDays(1), now.plusDays(1).plusHours(1));
        var write = new WorkspaceWrite(null, List.of(event));
        write.validate(now);
        assertEquals(EXECUTE, write.decide("请新增日程明天 09:00-10:00 例会", new WorkspaceWrite.Intent("execute", "请新增日程明天 09:00-10:00 例会"), false, now));
        assertEquals(DECLINE, write.decide("不要新增日程明天 09:00-10:00 例会", new WorkspaceWrite.Intent("execute", "不要新增日程明天 09:00-10:00 例会"), false, now));
        assertEquals(CONFIRM, write.decide("新增日程今天 09:00-10:00 例会", new WorkspaceWrite.Intent("execute", "新增日程今天 09:00-10:00 例会"), false, now));
        assertEquals(CONFIRM, write.decide("新增日程明天 09:00-10:30 例会", new WorkspaceWrite.Intent("execute", "新增日程明天 09:00-10:30 例会"), false, now));
        assertEquals(CONFIRM, new WorkspaceWrite(null, List.of(event, event))
                .decide("新增日程明天 09:00-10:00 例会", new WorkspaceWrite.Intent("execute", "新增日程明天 09:00-10:00 例会"), false, now));
    }

    @Test void naturalRequestRequiresCurrentEvidenceAndNoAttachment() {
        var event = new CalendarInsert("去医院", null, now.plusDays(1), now.plusDays(1).plusHours(2));
        var write = new WorkspaceWrite(null, List.of(event));
        String q = "明天上午九点提醒我去医院，预计两个小时";
        var intent = new WorkspaceWrite.Intent("execute", q);
        assertEquals(EXECUTE, write.decide(q, intent, false, now));
        assertEquals(CONFIRM, write.decide(q, null, false, now));
        String vague = "帮我安排明天去医院";
        assertEquals(ASK, write.decide(vague, new WorkspaceWrite.Intent("execute", vague), false, now));
        assertEquals(CONFIRM, write.decide(q, intent, true, now));
        assertEquals(CONFIRM, write.decide("周五去医院", intent, false, now));
        assertEquals(DECLINE, write.decide("如果" + q, intent, false, now));
        assertEquals(ASK, write.decide(q, new WorkspaceWrite.Intent("clarify", q), false, now));
    }

    @Test void statusChangeCannotClearDueDateOrAuthorizeDeletion() {
        var mapper = new ObjectMapper();
        var fields = new java.util.HashMap<String,Object>();
        fields.put("title", "报告");
        fields.put("action", "taskEdit");
        fields.put("status", "done");
        var question = "把任务报告标记为已完成";
        assertEquals(EXECUTE, decision(mapper, fields, question));
        fields.put("clearDue", true);
        assertEquals(CONFIRM, decision(mapper, fields, question));
        fields.clear();
        fields.put("action", "taskDelete");
        fields.put("title", "报告");
        assertEquals(CONFIRM, decision(mapper, fields, question));
        assertEquals(DECLINE, decision(mapper, fields, "如果删除任务报告呢？"));
        assertEquals(CONFIRM, decision(mapper, fields, "删除任务报告"));
    }

    private WorkspaceWrite.Decision decision(ObjectMapper mapper, java.util.Map<String,Object> fields, String text) {
        var write = new WorkspaceWrite(List.of(mapper.convertValue(fields, WorkspaceAction.class)), null);
        write.validate(now);
        return write.decide(text, new WorkspaceWrite.Intent("execute", text), false, now);
    }
}
