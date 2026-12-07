package grok_connect.handlers;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

// grok.connect.pipelineFetch: unset follows the processor count, an explicit value always wins.
public class SessionHandlerPipelineTest {
    @Test
    public void unsetIsOnOnlyWithMoreThanOneProcessor() {
        Assertions.assertFalse(SessionHandler.pipelineEnabled(null, 1));
        Assertions.assertTrue(SessionHandler.pipelineEnabled(null, 2));
        Assertions.assertTrue(SessionHandler.pipelineEnabled(null, 8));
    }

    @Test
    public void explicitValueWinsOverTheProcessorCount() {
        Assertions.assertTrue(SessionHandler.pipelineEnabled("true", 1));
        Assertions.assertTrue(SessionHandler.pipelineEnabled("TRUE", 1));
        Assertions.assertFalse(SessionHandler.pipelineEnabled("false", 8));
        Assertions.assertFalse(SessionHandler.pipelineEnabled("", 8), "a bare -Dgrok.connect.pipelineFetch is false, as before");
        Assertions.assertFalse(SessionHandler.pipelineEnabled("yes", 8));
    }
}
