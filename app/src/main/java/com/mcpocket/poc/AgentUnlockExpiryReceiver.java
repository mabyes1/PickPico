package com.mcpocket.poc;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** System alarm can recover cleanup even if the MCP service/process was killed. */
public final class AgentUnlockExpiryReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        AgentUnlockControl control = AgentUnlockControl.get(context);
        if (intent != null && "revoke".equals(intent.getAction())) control.revoke("revoked_by_owner");
        else control.alarmFired();
    }
}
