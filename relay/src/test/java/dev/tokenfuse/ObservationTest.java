package dev.tokenfuse;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ObservationTest {
    @Test void usageFramesAreSnapshotsAndDoneIsTerminal() throws Exception {
        var observation=new Observation(new ObjectMapper());
        observation.accept("""
            {"choices":[{"delta":{"content":"{}"}}]}
            """, true);
        String chunk="""
            {"usage":{"prompt_tokens":1000,"completion_tokens":500}}
            """;
        observation.accept(chunk,true);
        observation.accept(chunk,true);
        assertEquals("TRUNCATED",observation.fault(true));
        observation.accept("[DONE]",true);
        observation.accept("bad",true);
        assertNull(observation.fault(true));
        assertEquals(new Ledger.Usage(1000,500),observation.usage);
    }

    @Test void incompleteUsageIsNeverFree() throws Exception {
        var observation=new Observation(new ObjectMapper());
        observation.accept("""
            {"choices":[{"message":{"content":"{} {}"}}],"usage":{"prompt_tokens":0}}
            """,false);
        assertNull(observation.usage);
        assertEquals("BAD_JSON",observation.fault(true));
    }
}
