package com.notesagent.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.notesagent.agent.llm.NodeReplyStream;
import com.notesagent.api.ApiException;
import com.notesagent.tenant.TenantContext;
import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** One authenticated streaming turn. Agents own their tools, persistence and replay rules. */
final class TurnHarness {
    interface Work {
        void run(TurnHarness stream) throws IOException;
    }

    private final SseEmitter response;
    private final ObjectMapper mapper;

    private TurnHarness(ObjectMapper mapper, SseEmitter response) {
        this.mapper = mapper;
        this.response = response;
    }

    static TurnHarness background(ObjectMapper mapper) { return new TurnHarness(mapper, null); }

    static SseEmitter start(UUID owner, ObjectMapper mapper, long timeout, String code,
                            String fallback, Runnable cleanup, Work work) {
        var stream = new TurnHarness(mapper, new SseEmitter(timeout));
        Thread.startVirtualThread(() -> {
            TenantContext.set(owner);
            try {
                work.run(stream);
            } catch (ApiException error) {
                stream.send("error", Map.of("code", error.code(), "message", error.getMessage(), "status", error.status()));
            } catch (IOException | RuntimeException error) {
                stream.send("error", Map.of("code", code, "message", fallback));
            } finally {
                TenantContext.clear();
                try {
                    cleanup.run();
                } finally {
                    stream.response.complete();
                }
            }
        });
        return stream.response;
    }

    NodeReplyStream.LivePreview preview() {
        return new NodeReplyStream.LivePreview(delta -> send(delta == null ? "preview-reset" : "delta",
                delta == null ? Map.of() : delta), fragment -> send("reasoning", fragment));
    }

    void send(String name, Object payload) {
        if (response == null) return;
        try {
            response.send(SseEmitter.event().name(name).data(mapper.writeValueAsString(payload)));
        } catch (IOException | IllegalStateException ignored) {
            // Finish and persist the turn even when the browser disconnects.
        }
    }
}
