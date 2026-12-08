package com.mcpocket.poc;

import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

public class AgentUnlockRuntimeTest {
    @Test public void noModeCanReplaceDedicatedOwnerConsentAndPinIsNeverAnArgument() throws Exception {
        for (String mode : new String[]{"ask", "auto_approve", "yolo"}) {
            McpToolActions actions = mock(McpToolActions.class, CALLS_REAL_METHODS);
            when(actions.approvalMode()).thenReturn(mode);
            when(actions.phoneUnlock(any(), anyLong())).thenReturn(new JSONObject().put("authorized", false));
            CommandRuntime runtime = new CommandRuntime(actions);
            runtime.execute("phone.unlock", new JSONObject().put("action", "request"), 1);
            verify(actions, never()).requestApproval(anyString(), anyString(), anyString(), any(), anyLong());
            verify(actions).phoneUnlock(any(), eq(1L));
            assertThrows(CommandRuntime.CommandInputException.class, () -> runtime.execute("phone.unlock",
                    new JSONObject().put("action", "grant"), 2));
            assertThrows(CommandRuntime.CommandInputException.class, () -> runtime.execute("phone.unlock",
                    new JSONObject().put("action", "unlock").put("pin", "not-a-real-pin"), 2));
            assertFalse(runtime.schema("phone.unlock").getJSONObject("properties").has("pin"));
        }
    }
}
