package com.notesagent.chat;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.notesagent.api.ApiException;
import java.io.IOException;
import java.time.LocalDate;
import java.util.function.Consumer;

/** Forward prose immediately, holding back only a possible marker and the structured suffix. */
final class ProposalStream {
    private static final String MARKER = "<schedule>";
    private static final String END = "</schedule>";
    private final Consumer<String> emit;
    private final Runnable firstText;
    private final StringBuilder pending = new StringBuilder();
    private final StringBuilder visible = new StringBuilder();
    private boolean plan;

    ProposalStream(Consumer<String> emit, Runnable firstText) {
        this.emit = emit;
        this.firstText = firstText;
    }

    void accept(String fragment) {
        pending.append(fragment.replace("\0", ""));
        if (pending.length() + visible.length() > 48000) throw tooLong();
        if (plan) return;
        int marker = pending.indexOf(MARKER);
        if (marker >= 0) {
            publish(marker);
            pending.delete(0, MARKER.length());
            plan = true;
            return;
        }
        int keep = Math.min(pending.length(), MARKER.length() - 1);
        while (keep > 0 && !MARKER.startsWith(pending.substring(pending.length() - keep))) keep--;
        publish(pending.length() - keep);
    }

    private void publish(int length) {
        if (length == 0) return;
        if (visible.length() + length > 24000) throw tooLong();
        if (visible.isEmpty()) firstText.run();
        String delta = pending.substring(0, length);
        pending.delete(0, length);
        visible.append(delta);
        emit.accept(delta);
    }

    private ApiException tooLong() {
        return new ApiException(502, "CHIEF_REPLY_TOO_LONG", "回复过长，请缩短规划范围。");
    }

    void flush() { if (!plan) publish(pending.length()); }
    boolean hasPlan() { return plan; }
    String answer() { return visible.toString().strip(); }

    void notice(String message) {
        pending.setLength(0);
        pending.append("\n\n").append(message);
        publish(pending.length());
    }

    record Candidate(LocalDate day, ChiefDayPlans.Contents contents, java.util.List<SchedulePatch.Edit> changes, java.util.List<CalendarInsert> createEvents, WorkspaceAction tool, java.util.List<WorkspaceAction> tools, WorkspaceWrite.Intent intent) {}

    Candidate parse(ObjectMapper mapper) throws IOException {
        String raw = pending.toString().strip();
        if (!raw.endsWith(END)) throw new IllegalArgumentException();
        var candidate = mapper.readerFor(Candidate.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                        DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .<Candidate>readValue(raw.substring(0, raw.length() - END.length()));
        if (candidate == null) throw new IllegalArgumentException();
        if (candidate.tools() != null) {
            if (candidate.tool() != null || candidate.createEvents() != null || candidate.day() != null
                    || candidate.contents() != null || candidate.changes() != null) throw new IllegalArgumentException();
            WorkspaceCommand.validateBatch(candidate.tools());
            return candidate;
        }
        if (candidate.tool() != null) {
            if (candidate.createEvents() != null || candidate.day() != null || candidate.changes() != null || candidate.contents() != null)
                throw new IllegalArgumentException();
            candidate.tool().validate();
            return candidate;
        }
        if (candidate.createEvents() != null) {
            if (candidate.day() != null || candidate.changes() != null || candidate.contents() != null)
                throw new IllegalArgumentException();
            return candidate;
        }
        if (candidate.day() == null) throw new IllegalArgumentException();
        if (candidate.changes() != null) {
            if (candidate.contents() != null) throw new IllegalArgumentException();
            return candidate;
        }
        var contents = ChiefDayPlans.validate(candidate.contents());
        String previousEnd = "";
        boolean task = false;
        for (var block : contents.blocks()) {
            if (block.start().compareTo(previousEnd) < 0) throw new IllegalArgumentException();
            previousEnd = block.end();
            task |= "task".equals(block.kind());
        }
        if (!task) throw new IllegalArgumentException();
        return new Candidate(candidate.day(), contents, null, null, null, null, null);
    }
}
