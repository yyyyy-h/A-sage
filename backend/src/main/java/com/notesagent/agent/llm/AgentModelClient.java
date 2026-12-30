package com.notesagent.agent.llm;

import static com.notesagent.agent.AgentBudget.LIMITS;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.notesagent.auth.AccountModelKeys;
import com.notesagent.tenant.TenantContext;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.function.Consumer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** The authenticated Python gateway owns provider selection and the vendor protocol. */
@Component
@ConditionalOnProperty(name = "llm.enabled", havingValue = "true")
public class AgentModelClient implements LlmClient {
    private final AccountModelKeys keys;
    private final RestClient client;
    private final ObjectMapper mapper;

    public AgentModelClient(LlmProperties props, AccountModelKeys keys, ObjectMapper mapper,
                            @Value("${agent.base-url}") String baseUrl) {
        this.keys = keys;
        this.mapper = mapper;
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(5));
        factory.setReadTimeout(Duration.ofSeconds(Math.max(props.getTimeoutSeconds() + 5L, LIMITS.seconds() + 30L)));
        client = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
    }

    private RestClient.RequestBodySpec request(String system, String user, boolean stream, boolean workspace) {
        var headers = new HttpHeaders();
        keys.forward(headers, TenantContext.require());
        return client.post().uri("/internal/model/complete").headers(h -> h.addAll(headers))
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("system", system, "user", user, "stream", stream, "workspace", workspace));
    }

    @Override
    public Completion complete(String system, String user) {
        var call = request(system, user, false, false);
        try {
            var result = call.retrieve().body(Completion.class);
            if (result != null && result.text() != null && !result.text().isBlank()) return result;
        } catch (RuntimeException ignored) {
            // Never propagate transport details or the upstream response body to the caller.
        }
        throw new LlmUnavailableException("模型调用失败");
    }

    @Override
    public void streamComplete(String system, String user, Consumer<String> onDelta) {
        var call = request(system, user, true, onDelta instanceof ContextStream);
        if (onDelta instanceof ContextStream sink && sink.graphHeader() != null)
            call.header("X-Graph-Run", sink.graphHeader());
        if (onDelta instanceof ContextStream sink && sink.readCapability() != null)
            call.header("X-Workspace-Read", sink.readCapability());
        if (onDelta instanceof ContextStream sink && sink.writeCapability() != null)
            call.header("X-Workspace-Write", sink.writeCapability());
        try {
            call.exchange((request, response) -> {
                if (!response.getStatusCode().is2xxSuccessful()) throw new IOException();
                var reader = new BufferedReader(new InputStreamReader(response.getBody(), StandardCharsets.UTF_8));
                boolean received = false;
                for (String line; (line = reader.readLine()) != null;) {
                    JsonNode event = mapper.readTree(line);
                    if (event.has("error")) break;
                    if (event.has("reading") && onDelta instanceof ContextStream sink) {
                        sink.reading(event.path("reading").asText());
                        continue;
                    }
                    if (event.path("result").isObject() && (received || event.path("result").path("observedSubmission").asBoolean(false))) {
                        var result = event.path("result");
                        if (onDelta instanceof ContextStream sink) sink.disposition(result.path("disposition").asText());
                        var usage = result.path("context");
                        if (onDelta instanceof ContextStream sink && usage.isObject()) {
                            var sources = new java.util.HashMap<String, Integer>();
                            usage.path("sources").fields().forEachRemaining(field ->
                                    sources.put(field.getKey(), field.getValue().asInt()));
                            sink.context(usage.path("lastInput").asInt(result.path("tokensIn").asInt()), usage.path("window").asInt(),
                                    usage.path("omitted").asInt(), sources);
                        }
                        return null;
                    }
                    if (!event.path("delta").isTextual()) break;
                    String text = event.get("delta").textValue();
                    received |= !text.isBlank();
                    onDelta.accept(text);
                }
                throw new IOException("Missing model completion");
            });
        } catch (RuntimeException failure) {
            throw new LlmUnavailableException("模型流式响应未完成");
        }
    }
}
