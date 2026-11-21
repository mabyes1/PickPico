package com.mcpocket.poc;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;


import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

final class SelfUpdateManager {
    private static final long MAX_APK_BYTES = 250L * 1024L * 1024L;
    private static final long MAX_MANIFEST_BYTES = 256L * 1024L;
    private static final AtomicBoolean ACTIVE = new AtomicBoolean(false);
    private static Intent pendingConfirmationIntent;

    private SelfUpdateManager() {
    }

    static JSONObject status(Context context, long callCount) {
        JSONObject state = SelfUpdateState.read(context);
        PackageInfo current = currentPackage(context);
        long currentVersionCode = current == null ? -1L : versionCode(current);
        long candidateVersionCode = state.optLong("candidateVersionCode", -1L);
        long lastUpdateTime = current == null ? 0L : current.lastUpdateTime;
        if (state.optBoolean("running") && state.has("sessionId") && candidateVersionCode > currentVersionCode
                && context.getPackageManager().getPackageInstaller().getSessionInfo(state.optInt("sessionId")) != null)
            ACTIVE.set(true);
        if (state.optBoolean("running", false)
                && !ACTIVE.get()
                && isInFlightState(state) && !shouldMarkInstalled(state, currentVersionCode, candidateVersionCode, lastUpdateTime)) {
            SelfUpdateState.put(state, "status", "failed");
            SelfUpdateState.put(state, "running", false);
            SelfUpdateState.put(state, "interrupted", true);
            SelfUpdateState.put(state, "error", "Update interrupted; call app.update_latest to resume.");
            SelfUpdateState.put(state, "completedAt", Instant.now().toString());
            File interruptedCandidate = SelfUpdateState.candidateFile(context);
            if (interruptedCandidate.isFile()) {
                interruptedCandidate.delete();
            }
            SelfUpdateState.write(context, state);
        }
        if (shouldMarkInstalled(state, currentVersionCode, candidateVersionCode, lastUpdateTime)) {
            SelfUpdateState.put(state, "status", "installed");
            SelfUpdateState.put(state, "running", false);
            SelfUpdateState.put(state, "completedAt", Instant.now().toString());
            ACTIVE.set(false);
            File candidate = SelfUpdateState.candidateFile(context);
            if (candidate.isFile()) {
                candidate.delete();
            }
            SelfUpdateState.write(context, state);
        }
        if ("installed".equals(state.optString("status"))) { state.remove("message"); state.remove("error"); state.remove("interrupted"); state.remove("confirmationNotification"); }
        SelfUpdateState.put(state, "active", ACTIVE.get());
        SelfUpdateState.put(state, "canRequestPackageInstalls", canRequestPackageInstalls(context));
        SelfUpdateState.put(state, "currentVersionName", current == null ? "unknown" : current.versionName);
        SelfUpdateState.put(state, "currentVersionCode", currentVersionCode);
        SelfUpdateState.put(state, "toolCallCount", callCount);
        return state;
    }

    static JSONObject start(Context context, JSONObject arguments, long callCount) {
        String url = arguments.optString("url", "").trim();
        // Optional for direct installs: the full signing certificate already proves origin.
        // The update channel always supplies it, so a published APK is pinned byte-for-byte.
        String expectedSha256 = arguments.optString("sha256", "").trim().toLowerCase(Locale.ROOT);
        boolean allowSameVersion = arguments.optBoolean("allowSameVersion", false);

        if (!isAllowedUrl(url)) {
            throw new CommandRuntime.CommandInputException("app.update url must use http:// or https://");
        }
        if (!expectedSha256.isEmpty() && !expectedSha256.matches("[0-9a-f]{64}")) {
            throw new CommandRuntime.CommandInputException("app.update sha256 must be exactly 64 hexadecimal characters when supplied");
        }
        status(context, callCount);
        if (!ACTIVE.compareAndSet(false, true)) {
            JSONObject current = status(context, callCount);
            SelfUpdateState.put(current, "started", false);
            SelfUpdateState.put(current, "alreadyRunning", true);
            return current;
        }

        File candidate = SelfUpdateState.candidateFile(context);
        if (candidate.exists()) {
            candidate.delete();
        }

        JSONObject state = SelfUpdateState.json("downloading", true);
        SelfUpdateState.put(state, "started", true);
        SelfUpdateState.put(state, "alreadyRunning", false);
        SelfUpdateState.put(state, "url", url);
        if (!expectedSha256.isEmpty()) SelfUpdateState.put(state, "expectedSha256", expectedSha256);
        SelfUpdateState.put(state, "bytesDownloaded", 0L);
        SelfUpdateState.put(state, "startedAt", Instant.now().toString());
        copyIfPresent(arguments, state, "channel");
        copyIfPresent(arguments, state, "manifestUrl");
        copyIfPresent(arguments, state, "latestVersionName");
        copyIfPresent(arguments, state, "latestVersionCode");
        SelfUpdateState.write(context, state);

        Context appContext = context.getApplicationContext();
        new Thread(
                () -> runUpdate(appContext, url, expectedSha256, allowSameVersion),
                "mcpocket-self-update").start();

        SelfUpdateState.put(state, "toolCallCount", callCount);
        return state;
    }

    static JSONObject checkLatest(Context context, JSONObject arguments, long callCount) {
        String manifestUrl = "";
        try {
            manifestUrl = resolveManifestUrl(context, arguments);
            JSONObject manifest = fetchManifest(manifestUrl);
            validateManifest(manifest);

            PackageInfo current = currentPackage(context);
            long currentVersionCode = versionCode(current);
            long latestVersionCode = manifest.optLong("versionCode", -1L);

            return new JSONObject()
                    .put("channel", manifest.optString("channel", "stable"))
                    .put("manifestUrl", manifestUrl)
                    .put("currentVersionName", current == null ? "unknown" : current.versionName)
                    .put("currentVersionCode", currentVersionCode)
                    .put("latestVersionName", manifest.optString("versionName", "unknown"))
                    .put("latestVersionCode", latestVersionCode)
                    .put("updateAvailable", latestVersionCode > currentVersionCode)
                    .put("apkUrl", manifest.getString("apkUrl"))
                    .put("sha256", manifest.getString("sha256").toLowerCase(Locale.ROOT))
                    .put("publishedAt", manifest.optString("publishedAt", ""))
                    .put("toolCallCount", callCount);
        } catch (CommandRuntime.CommandInputException error) {
            throw error;
        } catch (Exception error) {
            throw new CommandRuntime.CommandInputException(
                    "Unable to check PickPico update channel: "
                            + error.getClass().getSimpleName() + ": " + error.getMessage());
        }
    }

    static JSONObject startLatest(Context context, JSONObject arguments, long callCount) {
        JSONObject latest = checkLatest(context, arguments, callCount);
        return startResolvedLatest(context, latest, callCount);
    }

    static JSONObject startResolvedLatest(Context context, JSONObject latest, long callCount) {
        if (!latest.optBoolean("updateAvailable", false)) {
            SelfUpdateState.put(latest, "started", false);
            SelfUpdateState.put(latest, "status", "up_to_date");
            return latest;
        }

        JSONObject direct = new JSONObject();
        SelfUpdateState.put(direct, "url", latest.optString("apkUrl", ""));
        SelfUpdateState.put(direct, "sha256", latest.optString("sha256", ""));
        SelfUpdateState.put(direct, "allowSameVersion", false);
        SelfUpdateState.put(direct, "channel", latest.optString("channel", "stable"));
        SelfUpdateState.put(direct, "manifestUrl", latest.optString("manifestUrl", ""));
        SelfUpdateState.put(direct, "latestVersionName", latest.optString("latestVersionName", ""));
        SelfUpdateState.put(direct, "latestVersionCode", latest.optLong("latestVersionCode", -1L));
        return start(context, direct, callCount);
    }

    static void markFinished() {
        ACTIVE.set(false);
    }

    static JSONObject installStagedFromForeground(Context context) {
        File candidate = SelfUpdateState.candidateFile(context);
        if (!candidate.isFile() || candidate.length() <= 0L) {
            throw new CommandRuntime.CommandInputException("No staged PickPico update APK is available");
        }

        if (!canRequestPackageInstalls(context)) {
            JSONObject setup = SelfUpdateState.read(context);
            SelfUpdateState.put(setup, "status", "requires_setup");
            SelfUpdateState.put(setup, "running", false);
            SelfUpdateState.put(setup, "requiresSetup", true);
            SelfUpdateState.put(setup, "setupAction", "allow_install_unknown_apps");
            SelfUpdateState.put(setup, "updatedAt", Instant.now().toString());
            SelfUpdateState.write(context, setup);
            launchInstallSourceSettings(context);
            return setup;
        }

        try {
            Intent confirmation = takePendingConfirmationIntent();
            if (confirmation != null) context.startActivity(confirmation);
            else { verifyCandidate(context, candidate, false); installVerified(context, candidate); }
            return status(context, 0);
        } catch (Exception error) { throw new IllegalStateException("Update install failed", error); }
    }

    static boolean hasInstallableCandidate(Context context) {
        File candidate = SelfUpdateState.candidateFile(context);
        if (!candidate.isFile() || candidate.length() <= 0L) {
            return false;
        }
        JSONObject state = SelfUpdateState.read(context);
        PackageInfo current = currentPackage(context);
        long candidateVersionCode = state.optLong("candidateVersionCode", -1L);
        long currentVersionCode = versionCode(current);
        return candidateVersionCode > currentVersionCode;
    }

    static synchronized void setPendingConfirmationIntent(Intent intent) {
        pendingConfirmationIntent = intent == null ? null : new Intent(intent);
    }

    static synchronized Intent takePendingConfirmationIntent() {
        Intent intent = pendingConfirmationIntent;
        pendingConfirmationIntent = null;
        return intent;
    }

    private static void runUpdate(
            Context context,
            String url,
            String expectedSha256,
            boolean allowSameVersion) {
        try {
            File candidate = SelfUpdateState.candidateFile(context);
            String actualSha256 = download(context, url, candidate);
            if (!expectedSha256.isEmpty() && !actualSha256.equals(expectedSha256)) {
                throw new IllegalStateException(
                        "APK SHA-256 mismatch: expected " + expectedSha256 + " but got " + actualSha256);
            }

            JSONObject verified = verifyCandidate(context, candidate, allowSameVersion);
            SelfUpdateState.put(verified, "status", "staging");
            SelfUpdateState.put(verified, "installRequestedAtMs", System.currentTimeMillis());
            SelfUpdateState.put(verified, "running", true);
            SelfUpdateState.put(verified, "url", url);
            SelfUpdateState.put(verified, "sha256", actualSha256);
            SelfUpdateState.put(verified, "sha256Verified", !expectedSha256.isEmpty());
            SelfUpdateState.put(verified, "bytesDownloaded", candidate.length());
            SelfUpdateState.put(verified, "updatedAt", Instant.now().toString());
            SelfUpdateState.write(context, verified);

            installVerified(context, candidate);
        } catch (Throwable error) {
            JSONObject failed = SelfUpdateState.read(context);
            SelfUpdateState.put(failed, "status", "failed");
            SelfUpdateState.put(failed, "running", false);
            SelfUpdateState.put(
                    failed,
                    "error",
                    error.getClass().getSimpleName() + ": " + error.getMessage());
            SelfUpdateState.put(failed, "completedAt", Instant.now().toString());
            SelfUpdateState.write(context, failed);
            ACTIVE.set(false);
        }
    }

    /** One way to hand a verified APK to Android; returns false when this path is not set up. */
    interface InstallPath {
        boolean install(Context context, File candidate) throws Exception;
    }

    static void installVerified(Context context, File candidate) throws Exception {
        installVerified(context, candidate, SelfUpdateManager::installWithPairedAdb, SelfUpdateManager::installWithSession);
    }

    /**
     * Paired ADB installs without a confirmation tap, but it depends on Wireless Debugging,
     * which Android can revoke or block per network. When it fails, the Android installer
     * session still completes the update; the ADB failure is kept for diagnosis.
     */
    static void installVerified(Context context, File candidate, InstallPath pairedAdb, InstallPath session) throws Exception {
        try {
            if (pairedAdb.install(context, candidate)) return;
        } catch (Exception error) {
            String message = String.valueOf(error.getMessage());
            JSONObject state = SelfUpdateState.read(context);
            SelfUpdateState.put(state, "pairedAdbError", message.length() > 300 ? message.substring(0, 300) + "…" : message);
            SelfUpdateState.write(context, state);
        }
        session.install(context, candidate);
    }

    private static boolean installWithPairedAdb(Context context, File candidate) throws Exception {
        PicoAdbManager adb = PicoAdbManager.get(context);
        JSONObject connection = adb.status();
        if (!connection.optBoolean("paired") || !DeveloperOptionsControl.hasPermission(context)
                || !(connection.optBoolean("connected") || adb.isAutoReconnectEnabled())) {
            return false;
        }
        JSONObject state = SelfUpdateState.read(context);
        SelfUpdateState.put(state, "debuggingBeforeUpdate", DeveloperOptionsControl.status(context));
        SelfUpdateState.put(state, "status", "installing"); SelfUpdateState.put(state, "running", true);
        SelfUpdateState.put(state, "installMode", "paired_adb"); SelfUpdateState.write(context, state); ACTIVE.set(true);
        try {
            DeveloperOptionsControl.setEnabled(context, true);
            JSONObject result = adb.execute(new JSONObject().put("args", new org.json.JSONArray()
                    .put("install").put("-r").put(candidate.getCanonicalPath())).put("timeoutMs", 30000), false, 0);
            if (!result.optBoolean("success")) throw new IllegalStateException(result.toString());
            return true;
        } catch (Exception error) { ACTIVE.set(false); restoreDebugging(context); throw error; }
    }

    private static boolean installWithSession(Context context, File candidate) throws Exception {
        PackageInstaller installer = context.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(context.getPackageName()); params.setSize(candidate.length());
        if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        int id = installer.createSession(params);
        try (PackageInstaller.Session session = installer.openSession(id)) {
            try (InputStream input = new FileInputStream(candidate); OutputStream output = session.openWrite("base.apk", 0, candidate.length())) {
                byte[] buffer = new byte[65536]; int read;
                while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
                session.fsync(output);
            }
            JSONObject state = SelfUpdateState.read(context);
            SelfUpdateState.put(state, "status", "installing"); SelfUpdateState.put(state, "running", true);
            SelfUpdateState.put(state, "installMode", "android_session"); SelfUpdateState.put(state, "sessionId", id);
            SelfUpdateState.write(context, state); ACTIVE.set(true);
            Intent callback = new Intent(context, SelfUpdateInstallReceiver.class).putExtra("sessionId", id);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            session.commit(PendingIntent.getBroadcast(context, id, callback, flags).getIntentSender());
            return true;
        } catch (Exception error) { ACTIVE.set(false); installer.abandonSession(id); throw error; }
    }

    static void restoreDebugging(Context context) {
        JSONObject state = SelfUpdateState.read(context), before = state.optJSONObject("debuggingBeforeUpdate");
        if (before == null) return;
        DeveloperOptionsControl.restore(context, before);
        state.remove("debuggingBeforeUpdate"); SelfUpdateState.write(context, state);
    }

    private static String download(Context context, String url, File target) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(15000);
        connection.setReadTimeout(30000);
        connection.setInstanceFollowRedirects(true);
        connection.setRequestProperty("User-Agent", "PickPico-SelfUpdate/1");

        int status = connection.getResponseCode();
        if (status < 200 || status >= 300) {
            connection.disconnect();
            throw new IllegalStateException("Update download returned HTTP " + status);
        }

        long declaredLength = connection.getContentLengthLong();
        if (declaredLength > MAX_APK_BYTES) {
            connection.disconnect();
            throw new IllegalStateException("Update APK exceeds 250 MiB limit");
        }

        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        long total = 0L;
        long nextProgressWrite = 1024L * 1024L;
        try (InputStream input = connection.getInputStream();
             FileOutputStream output = new FileOutputStream(target, false)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                if (read == 0) {
                    continue;
                }
                total += read;
                if (total > MAX_APK_BYTES) {
                    throw new IllegalStateException("Update APK exceeds 250 MiB limit");
                }
                output.write(buffer, 0, read);
                digest.update(buffer, 0, read);

                if (total >= nextProgressWrite) {
                    JSONObject progress = SelfUpdateState.read(context);
                    SelfUpdateState.put(progress, "status", "downloading");
                    SelfUpdateState.put(progress, "running", true);
                    SelfUpdateState.put(progress, "bytesDownloaded", total);
                    if (declaredLength > 0) {
                        SelfUpdateState.put(progress, "totalBytes", declaredLength);
                    }
                    SelfUpdateState.put(progress, "updatedAt", Instant.now().toString());
                    SelfUpdateState.write(context, progress);
                    nextProgressWrite = total + 1024L * 1024L;
                }
            }
            output.getFD().sync();
        } finally {
            connection.disconnect();
        }

        if (declaredLength >= 0 && total != declaredLength) throw new IllegalStateException("Update download incomplete");
        return toHex(digest.digest());
    }

    static String resolveManifestUrl(Context context, JSONObject arguments) {
        String explicit = arguments == null ? "" : arguments.optString("manifestUrl", "").trim();
        if (!explicit.isEmpty()) {
            if (!isAllowedUrl(explicit)) {
                throw new CommandRuntime.CommandInputException("manifestUrl must use http:// or https://");
            }
            return explicit;
        }
        String relay = context == null ? "" : context
                .getSharedPreferences(McpNodeService.PREFS, Context.MODE_PRIVATE)
                .getString(McpNodeService.KEY_RELAY_BASE_URL, "");
        return updateManifestForRelay(relay);
    }

    static String updateManifestForRelay(String relay) {
        if (relay == null || relay.trim().isEmpty()) {
            throw new CommandRuntime.CommandInputException(
                    "No update source configured. Set your own Relay URL or provide manifestUrl.");
        }
        return RelayClient.normalizeBaseUrl(relay) + "/v1/update/latest";
    }

    private static JSONObject fetchManifest(String manifestUrl) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(manifestUrl).openConnection();
        connection.setConnectTimeout(15000);
        connection.setReadTimeout(15000);
        connection.setInstanceFollowRedirects(true);
        connection.setRequestProperty("Accept", "application/json");
        connection.setRequestProperty("User-Agent", "PickPico-UpdateChannel/1");
        try {
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) {
                throw new IllegalStateException("Update manifest returned HTTP " + status);
            }
            long declaredLength = connection.getContentLengthLong();
            if (declaredLength > MAX_MANIFEST_BYTES) {
                throw new IllegalStateException("Update manifest exceeds 256 KiB limit");
            }
            try (InputStream input = connection.getInputStream();
                 ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                long total = 0L;
                int read;
                while ((read = input.read(buffer)) >= 0) {
                    if (read == 0) {
                        continue;
                    }
                    total += read;
                    if (total > MAX_MANIFEST_BYTES) {
                        throw new IllegalStateException("Update manifest exceeds 256 KiB limit");
                    }
                    output.write(buffer, 0, read);
                }
                return new JSONObject(output.toString(StandardCharsets.UTF_8.name()));
            }
        } finally {
            connection.disconnect();
        }
    }

    static void validateManifest(JSONObject manifest) {
        long versionCode = manifest.optLong("versionCode", -1L);
        String versionName = manifest.optString("versionName", "").trim();
        String apkUrl = manifest.optString("apkUrl", "").trim();
        String sha256 = manifest.optString("sha256", "").trim().toLowerCase(Locale.ROOT);
        if (versionCode <= 0L) {
            throw new CommandRuntime.CommandInputException("Update manifest versionCode must be positive");
        }
        if (versionName.isEmpty() || versionName.length() > 128) {
            throw new CommandRuntime.CommandInputException("Update manifest versionName is missing or invalid");
        }
        if (!isAllowedUrl(apkUrl)) {
            throw new CommandRuntime.CommandInputException("Update manifest apkUrl must use http:// or https://");
        }
        // Published by scripts/publish-update.ps1; 0.17.46 and older clients also require it.
        if (!sha256.matches("[0-9a-f]{64}")) {
            throw new CommandRuntime.CommandInputException("Update manifest sha256 must be exactly 64 hexadecimal characters");
        }
    }

    static JSONObject verifyCandidate(
            Context context,
            File candidate,
            boolean allowSameVersion) throws Exception {
        PackageManager packageManager = context.getPackageManager();
        int signingFlags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                ? PackageManager.GET_SIGNING_CERTIFICATES
                : PackageManager.GET_SIGNATURES;

        PackageInfo candidateInfo = packageManager.getPackageArchiveInfo(
                candidate.getAbsolutePath(),
                signingFlags);
        if (candidateInfo == null) {
            throw new IllegalStateException("Downloaded file is not a readable APK");
        }
        if (!context.getPackageName().equals(candidateInfo.packageName)) {
            throw new IllegalStateException(
                    "APK package mismatch: expected " + context.getPackageName()
                            + " but got " + candidateInfo.packageName);
        }

        PackageInfo currentInfo = packageManager.getPackageInfo(context.getPackageName(), signingFlags);
        long currentVersionCode = versionCode(currentInfo);
        long candidateVersionCode = versionCode(candidateInfo);
        if (candidateVersionCode < currentVersionCode
                || (!allowSameVersion && candidateVersionCode == currentVersionCode)) {
            throw new IllegalStateException(
                    "APK versionCode " + candidateVersionCode
                            + " is not newer than installed versionCode " + currentVersionCode);
        }

        Set<String> currentCertificates = signingCertificates(currentInfo);
        Set<String> candidateCertificates = signingCertificates(candidateInfo);
        if (currentCertificates.isEmpty() || !currentCertificates.equals(candidateCertificates)) {
            throw new IllegalStateException("APK signing certificate does not match installed PickPico");
        }

        JSONObject verified = SelfUpdateState.json("verified", true);
        SelfUpdateState.put(verified, "packageName", candidateInfo.packageName);
        SelfUpdateState.put(verified, "currentVersionName", currentInfo.versionName);
        SelfUpdateState.put(verified, "currentVersionCode", currentVersionCode);
        SelfUpdateState.put(verified, "candidateVersionName", candidateInfo.versionName);
        SelfUpdateState.put(verified, "candidateVersionCode", candidateVersionCode);
        SelfUpdateState.put(verified, "signingCertificateMatches", true);
        return verified;
    }

    private static boolean canRequestPackageInstalls(Context context) {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O
                || context.getPackageManager().canRequestPackageInstalls();
    }

    private static void launchInstallSourceSettings(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        Intent settings = new Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + context.getPackageName()));
        settings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(settings);
    }

    private static PackageInfo currentPackage(Context context) {
        try {
            return context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static long versionCode(PackageInfo info) {
        if (info == null) {
            return -1L;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return info.getLongVersionCode();
        }
        return info.versionCode;
    }

    private static Set<String> signingCertificates(PackageInfo info) {
        Set<String> digests = new HashSet<>();
        Signature[] signatures;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && info.signingInfo != null) {
            signatures = info.signingInfo.hasMultipleSigners()
                    ? info.signingInfo.getApkContentsSigners()
                    : info.signingInfo.getSigningCertificateHistory();
        } else {
            signatures = info.signatures;
        }
        if (signatures == null) {
            return digests;
        }
        for (Signature signature : signatures) {
            digests.add(signature.toCharsString());
        }
        return digests;
    }

    private static boolean isAllowedUrl(String url) {
        return url.startsWith("https://") || url.startsWith("http://");
    }

    static boolean isInFlightState(JSONObject state) {
        String status = state == null ? "" : state.optString("status", "");
        return "downloading".equals(status) || "staging".equals(status) || "installing".equals(status);
    }

    static boolean shouldMarkInstalled(JSONObject state, long currentVersionCode, long candidateVersionCode) {
        return shouldMarkInstalled(state, currentVersionCode, candidateVersionCode, Long.MAX_VALUE);
    }

    /**
     * A newer installed version means the update landed. The same version (a development
     * reinstall) only counts once Android replaced the package after this install was requested.
     */
    static boolean shouldMarkInstalled(JSONObject state, long currentVersionCode, long candidateVersionCode, long lastUpdateTime) {
        if (candidateVersionCode <= 0L || "installed".equals(state == null ? "" : state.optString("status", ""))) return false;
        if (currentVersionCode != candidateVersionCode) return currentVersionCode > candidateVersionCode;
        long requested = state == null ? 0L : state.optLong("installRequestedAtMs", 0L);
        return requested <= 0L || lastUpdateTime >= requested;
    }

    private static void copyIfPresent(JSONObject source, JSONObject target, String key) {
        if (source.has(key)) {
            SelfUpdateState.put(target, key, source.opt(key));
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            result.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        }
        return result.toString();
    }
}
