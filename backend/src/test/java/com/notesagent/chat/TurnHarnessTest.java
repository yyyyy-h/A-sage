package com.notesagent.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TurnHarnessTest {
    @Test void unlimitedStreamIsStillAnHttpResponse() {
        var response = TurnHarness.start(UUID.randomUUID(), new ObjectMapper(), 0L,
                "error", "failed", () -> {}, stream -> stream.send("done", Map.of()));
        assertNotNull(response);
        assertEquals(Long.valueOf(0), response.getTimeout());
    }

    @Test void backgroundWorkDoesNotRequireAClient() {
        TurnHarness.background(new ObjectMapper()).send("done", Map.of());
    }
}
