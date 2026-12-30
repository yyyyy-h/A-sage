package com.notesagent.agent;

import static com.notesagent.agent.AgentBudget.LIMITS;

import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/** A server-selected tool scope. Capability checks and transactions remain inside the handlers. */
public final class ToolHarness {
    public enum Tool {
        CONTEXT, NOTES, LIBRARY, PREREQUISITES, WORKSPACE_QUERY,
        WORKSPACE_CHANGE, CALENDAR_INSERT, UNDO, APPLY_PLAN
    }

    public enum Permission {
        READ, REQUESTED_CHANGE, REQUESTED_INSERT, CONFIRMED_PLAN, REQUESTED_UNDO
    }

    public enum Scope {
        DIALOGUE(Set.of(Tool.CONTEXT, Tool.NOTES, Tool.LIBRARY)),
        TEACHING(Set.of(Tool.NOTES, Tool.LIBRARY, Tool.PREREQUISITES)),
        PROFILE(Set.of()),
        REVIEW(Set.of(Tool.CONTEXT, Tool.LIBRARY, Tool.WORKSPACE_QUERY)),
        CHIEF(Set.of(Tool.CONTEXT, Tool.LIBRARY, Tool.WORKSPACE_QUERY, Tool.WORKSPACE_CHANGE,
                Tool.CALENDAR_INSERT, Tool.UNDO, Tool.APPLY_PLAN));

        private final Set<Tool> allowed;
        Scope(Set<Tool> allowed) { this.allowed = allowed; }
    }

    private final Scope scope;
    private final AtomicBoolean writeStarted = new AtomicBoolean();

    public ToolHarness(Scope scope) { this.scope = scope; }

    private final Set<Object> commands = new java.util.HashSet<>();

    /** Bind one single-use permission guard to each distinct authorized command. */
    public synchronized ToolHarness nextCommand(Object command) {
        if (scope != Scope.CHIEF || command == null || commands.size() >= LIMITS.writes() || !commands.add(command))
            throw new SecurityException("Duplicate or unauthorized operation");
        return new ToolHarness(scope);
    }

    /** Never retry a handler, even on failure. A batch is one transactional write. */
    public <T> T execute(Tool tool, Permission permission, Supplier<T> handler) {
        if (!scope.allowed.contains(tool)) throw new SecurityException("Tool outside agent scope");
        Permission required = switch (tool) {
            case CONTEXT, NOTES, LIBRARY, PREREQUISITES, WORKSPACE_QUERY -> Permission.READ;
            case WORKSPACE_CHANGE -> Permission.REQUESTED_CHANGE;
            case CALENDAR_INSERT -> Permission.REQUESTED_INSERT;
            case APPLY_PLAN -> Permission.CONFIRMED_PLAN;
            case UNDO -> Permission.REQUESTED_UNDO;
        };
        if (permission != required || (required != Permission.READ && !writeStarted.compareAndSet(false, true))) {
            throw new SecurityException("Missing authorization or duplicate write");
        }
        return handler.get();
    }

    public <T> T read(Tool tool, Supplier<T> handler) {
        return execute(tool, Permission.READ, handler);
    }
}
