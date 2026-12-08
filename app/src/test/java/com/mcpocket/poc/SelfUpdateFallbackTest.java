package com.mcpocket.poc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import java.io.File;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public final class SelfUpdateFallbackTest {
    private Context context;
    private final File apk = new File("candidate.apk");
    private final AtomicInteger sessions = new AtomicInteger();
    private final SelfUpdateManager.InstallPath session = (c, f) -> { sessions.incrementAndGet(); return true; };

    @Before public void setUp() {
        context = RuntimeEnvironment.getApplication();
        SelfUpdateState.write(context, new JSONObject());
    }

    @Test public void pairedAdbSuccessSkipsTheInstallerSession() throws Exception {
        SelfUpdateManager.installVerified(context, apk, (c, f) -> true, session);
        assertEquals(0, sessions.get());
    }

    @Test public void withoutPairedAdbTheInstallerSessionRuns() throws Exception {
        SelfUpdateManager.installVerified(context, apk, (c, f) -> false, session);
        assertEquals(1, sessions.get());
        assertFalse(SelfUpdateState.read(context).has("pairedAdbError"));
    }

    @Test public void failedPairedAdbFallsBackAndKeepsTheReason() throws Exception {
        SelfUpdateManager.installVerified(context, apk, (c, f) -> {
            throw new IllegalStateException("{\"error\":{\"code\":\"picoadb_not_connected\"}}");
        }, session);
        assertEquals(1, sessions.get());
        assertTrue(SelfUpdateState.read(context).getString("pairedAdbError").contains("picoadb_not_connected"));
    }
}
