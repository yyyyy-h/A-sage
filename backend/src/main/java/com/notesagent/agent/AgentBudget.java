package com.notesagent.agent;

import com.fasterxml.jackson.databind.ObjectMapper;

public record AgentBudget(int rounds, int reads, int writes, int calls, int seconds, int retries, int stalls) {
    public static final AgentBudget LIMITS = load();

    private static AgentBudget load() {
        try (var input = AgentBudget.class.getResourceAsStream("/agent-budget.json")) {
            return new ObjectMapper().readValue(input, AgentBudget.class);
        } catch (java.io.IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }
}
