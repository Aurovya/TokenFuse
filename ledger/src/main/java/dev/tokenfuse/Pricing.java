package dev.tokenfuse;

import java.util.Map;

public record Pricing(long input, long output) {
    public static final Map<String, Pricing> RATES = Map.of(
            "deepseek-chat", new Pricing(2, 8),
            "qwen-turbo", new Pricing(1, 2));

    public long charge(long prompt, long completion) {
        if (prompt < 0 || completion < 0 || prompt > 100_000_000 || completion > 100_000_000)
            throw new IllegalArgumentException("invalid usage");
        return input * prompt + output * completion;
    }

    public static long reserve(String model, int bytes, int maxTokens) {
        return RATES.get(model).charge(Math.max(1000, bytes), maxTokens);
    }

    public static boolean fits(long spent, long pending, long limit) {
        return limit == 0 || spent <= limit - pending;
    }
}
