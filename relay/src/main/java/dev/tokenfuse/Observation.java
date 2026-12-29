package dev.tokenfuse;

import com.fasterxml.jackson.databind.*;
import java.io.IOException;

final class Observation {
    private final ObjectMapper mapper;
    private final StringBuilder content = new StringBuilder();
    Ledger.Usage usage;
    boolean done;

    Observation(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    void accept(String body, boolean stream) throws IOException {
        if (done) return;
        if (stream && body.equals("[DONE]")) {
            done = true;
            return;
        }
        JsonNode response = mapper.readTree(body);
        if (response == null || !response.isObject() || response.has("error")) throw new IOException("Bad response");
        var tokens = response.path("usage");
        var input = tokens.path("prompt_tokens");
        var output = tokens.path("completion_tokens");
        if (valid(input) && valid(output)) usage = new Ledger.Usage(input.longValue(), output.longValue());
        content.append(response.path("choices").path(0).path(stream ? "delta" : "message").path("content").asText(""));
        if (!stream) done = true;
    }

    private static boolean valid(JsonNode number) {
        return number.isIntegralNumber() && number.canConvertToLong()
                && number.longValue() >= 0 && number.longValue() <= 100_000_000;
    }

    String fault(boolean inspect) {
        if (!done) return "TRUNCATED";
        if (content.toString().isBlank()) return "EMPTY";
        if (inspect) {
            try {
                mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(content.toString());
            } catch (IOException e) {
                return "BAD_JSON";
            }
        }
        return null;
    }
}
