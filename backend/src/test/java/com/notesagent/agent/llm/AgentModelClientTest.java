package com.notesagent.agent.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.notesagent.auth.AccountModelKeys;
import com.notesagent.tenant.TenantContext;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AgentModelClientTest {
    @Test void forwardsOwnerAndRequiresTerminalEventWithoutRetry() throws Exception {
        var owner = UUID.randomUUID();
        var keys = mock(AccountModelKeys.class);
        doAnswer(call -> {
            HttpHeaders headers = call.getArgument(0);
            headers.set("X-Owner-Id", owner.toString());
            return null;
        }).when(keys).forward(any(), eq(owner));
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var count = new AtomicInteger();
        var mapper = new ObjectMapper();
        server.createContext("/internal/model/complete", exchange -> {
            int index = count.incrementAndGet();
            try (exchange) {
                var body = mapper.readTree(exchange.getRequestBody());
                if (!owner.toString().equals(exchange.getRequestHeaders().getFirst("X-Owner-Id"))
                        || body.path("stream").asBoolean() != (index > 1)) {
                    exchange.sendResponseHeaders(403, -1);
                    return;
                }
                String response = switch (index) {
                    case 1 -> "{\"model\":\"m\",\"text\":\"ALLOW\",\"tokensIn\":2,\"tokensOut\":1}";
                    case 2 -> "{\"delta\":\"你好\"}\n{\"result\":{}}\n";
                    case 5 -> "cap".equals(exchange.getRequestHeaders().getFirst("X-Workspace-Read"))
                            ? "{\"reading\":\"taskList\"}\n{\"delta\":\"完成\"}\n{\"result\":{}}\n"
                            : "{\"error\":true}\n";
                    case 3 -> "{\"delta\":\"partial\"}\n";
                    default -> "{\"delta\":\"partial\"}\n{\"error\":true}\n";
                };
                exchange.getResponseHeaders().set("Content-Type", index == 1 ? "application/json" : "application/x-ndjson");
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write(response.getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        TenantContext.set(owner);
        try {
            var client = new AgentModelClient(new LlmProperties(), keys, mapper,
                    "http://127.0.0.1:" + server.getAddress().getPort());
            assertEquals(new LlmClient.Completion("ALLOW", 2, 1, "m"), client.complete("s", "u"));
            var reply = new StringBuilder();
            client.streamComplete("s", "u", reply::append);
            assertEquals("你好", reply.toString());
            for (int i = 0; i < 2; i++) {
                assertThrows(LlmUnavailableException.class, () -> client.streamComplete("s", "u", reply::append));
            }
            var events = new java.util.ArrayList<String>();
            client.streamComplete("s", "u", new LlmClient.ContextStream() {
                public String readCapability() { return "cap"; }
                public void reading(String action) { events.add(action); }
                public void accept(String text) { events.add(text); }
                public void context(int input, int window, int omitted, java.util.Map<String,Integer> sources) {}
            });
            assertEquals(java.util.List.of("taskList", "完成"), events);
            assertEquals(5, count.get());
        } finally {
            TenantContext.clear();
            server.stop(0);
        }
    }
}
