package grok_connect.handlers;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

public class SessionHandlerPipelineTest {
    @Test
    public void unsetFollowsTheProcessorCountAndAnExplicitValueWins() {
        Assertions.assertFalse(SessionHandler.pipelineEnabled(null, 1));
        Assertions.assertTrue(SessionHandler.pipelineEnabled(null, 2));
        Assertions.assertTrue(SessionHandler.pipelineEnabled("true", 1));
        Assertions.assertFalse(SessionHandler.pipelineEnabled("false", 8));
    }
}
