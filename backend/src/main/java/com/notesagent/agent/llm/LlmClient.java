package com.notesagent.agent.llm;

/**
 * LLM 调用端口（M4.7 Provider SPI）。
 *
 * <p>刻意只暴露"发一段提示、拿一段文本"这一个能力：
 * - 不引入任何厂商 SDK（换供应商只换实现类，M32 的可替换要求）；
 * - 结构化输出的约束**不在这里**，而在上层用 JSON Schema 强校验（M4.4）。
 */
public interface LlmClient {

    interface ContextStream extends java.util.function.Consumer<String> {
        default String graphHeader() { return null; }
        default String writeCapability() { return null; }
        default String readCapability() { return null; }
        default void disposition(String value) {}
        default void reading(String action) {}
        void context(int inputTokens, int window, int omitted, java.util.Map<String, Integer> sources);
    }

    /** 一次调用结果（文本 + 用量，用于成本追踪）。 */
    record Completion(String text, int tokensIn, int tokensOut, String model) {
    }

    /**
     * 同步调用。
     *
     * @throws LlmUnavailableException 网络/鉴权/限流等任何不可用情况
     */
    Completion complete(String systemPrompt, String userPrompt);

    /**
     * 流式调用：每收到一段增量就回调一次。
     *
     * <p>默认实现退化为"一次性返回"——假模型/其它实现不必都支持流式，
     * 这样上层逻辑无需关心 provider 是否支持。
     */
    default void streamComplete(String systemPrompt, String userPrompt,
                                java.util.function.Consumer<String> onDelta) {
        onDelta.accept(complete(systemPrompt, userPrompt).text());
    }
}
