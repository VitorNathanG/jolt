package jolt.runtime;

import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class AgentTest {
    /** Without the agent, reloads never redefine classes in place. */
    @Test
    void unitTestsCanRedefineClasses() {
        assertTrue(Agent.available());
    }
}
