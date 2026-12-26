package com.notesagent.agent;

import com.notesagent.agent.ToolHarness.Scope;
import com.notesagent.agent.ToolHarness.Permission;
import com.notesagent.agent.ToolHarness.Tool;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ToolHarnessTest {
    @Test void writePermissionCannotBeGrantedByModelOutput() {
        for (var scope : Scope.values()) {
            var tools = new ToolHarness(scope);
            for (var tool : new Tool[]{Tool.UNDO, Tool.APPLY_PLAN, Tool.CALENDAR_INSERT, Tool.WORKSPACE_CHANGE}) {
                assertThrows(SecurityException.class, () -> tools.read(tool, () -> fail()));
                if (scope != Scope.CHIEF) {
                    assertThrows(SecurityException.class, () -> tools.execute(tool, Permission.REQUESTED_CHANGE, () -> fail()));
                }
            }
        }
        assertThrows(SecurityException.class, () -> new ToolHarness(Scope.PROFILE).read(Tool.NOTES, () -> fail()));
        assertThrows(SecurityException.class, () -> new ToolHarness(Scope.DIALOGUE).read(Tool.PREREQUISITES, () -> fail()));
        assertTrue(new ToolHarness(Scope.REVIEW).read(Tool.WORKSPACE_QUERY, () -> true).booleanValue());
    }

    @Test void failedWriteConsumesTurn() {
        var tools = new ToolHarness(Scope.CHIEF);
        assertThrows(SecurityException.class, () -> tools.execute(Tool.UNDO, Permission.REQUESTED_INSERT, () -> fail()));
        var attempts = new AtomicInteger();
        assertThrows(IllegalStateException.class, () -> tools.execute(Tool.CALENDAR_INSERT, Permission.REQUESTED_INSERT, () -> {
            attempts.incrementAndGet();
            throw new IllegalStateException();
        }));
        assertThrows(SecurityException.class, () -> tools.execute(Tool.UNDO, Permission.REQUESTED_UNDO, attempts::incrementAndGet));
        assertEquals(1, attempts.get());
    }
}
