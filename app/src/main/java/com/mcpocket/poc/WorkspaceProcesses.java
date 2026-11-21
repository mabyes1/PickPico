package com.mcpocket.poc;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.StatFs;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import org.json.JSONException;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Shell processes, workspace files, the bundled Node.js program and the dev workbench.
 * Owns its process sessions; McpNodeService forwards the matching McpToolActions here.
 */
final class WorkspaceProcesses {
    private static final int MAX_PROCESS_SESSIONS = 20;

    private final Context context;
    private final LinkedHashMap<String, ProcessSession> processSessions = new LinkedHashMap<>();

    WorkspaceProcesses(Context context) {
        this.context = context;
    }

    JSONObject phoneExec(String command, long callCount) throws JSONException {
        List<String> argv = commandArgv(command);
        if (argv == null) {
            return new JSONObject()
                    .put("command", command)
                    .put("executed", false)
                    .put("error", "Command is not allowlisted")
                    .put("toolCallCount", callCount);
        }

        long started = SystemClock.elapsedRealtime();
        Process process = null;
        try {
            process = new ProcessBuilder(argv)
                    .redirectErrorStream(true)
                    .start();
            boolean finished = process.waitFor(3, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                recordExec(command, callCount, "timed out");
                return new JSONObject()
                        .put("command", command)
                        .put("argv", new org.json.JSONArray(argv))
                        .put("executed", true)
                        .put("timedOut", true)
                        .put("durationMs", SystemClock.elapsedRealtime() - started)
                        .put("toolCallCount", callCount);
            }

            String output = readProcessOutput(process.getInputStream(), 32 * 1024);
            int exitCode = process.exitValue();
            recordExec(command, callCount, "exit " + exitCode);
            return new JSONObject()
                    .put("command", command)
                    .put("argv", new org.json.JSONArray(argv))
                    .put("executed", true)
                    .put("timedOut", false)
                    .put("exitCode", exitCode)
                    .put("stdout", output)
                    .put("durationMs", SystemClock.elapsedRealtime() - started)
                    .put("timestamp", Instant.now().toString())
                    .put("toolCallCount", callCount);
        } catch (Exception error) {
            recordExec(command, callCount, error.getClass().getSimpleName());
            return new JSONObject()
                    .put("command", command)
                    .put("argv", new org.json.JSONArray(argv))
                    .put("executed", false)
                    .put("error", error.getClass().getSimpleName() + ": " + error.getMessage())
                    .put("durationMs", SystemClock.elapsedRealtime() - started)
                    .put("toolCallCount", callCount);
        } finally {
            if (process != null) {
                process.destroy();
            }
        }
    }

    JSONObject execCommand(JSONObject arguments, long callCount) throws JSONException {
        String command = arguments.optString("command", "");
        String cwd = arguments.optString("cwd", "");
        String stdin = arguments.optString("stdin", "");
        int timeoutMs = arguments.optInt("timeoutMs", 30000);
        int maxOutputBytes = arguments.optInt("maxOutputBytes", 65536);
        boolean background = arguments.optBoolean("background", false);
        JSONObject env = arguments.optJSONObject("env");

        long started = SystemClock.elapsedRealtime();
        Process process = null;
        StreamCapture stdoutCapture = null;
        StreamCapture stderrCapture = null;
        Thread stdoutThread = null;
        Thread stderrThread = null;
        ProcessExecution execution = null;
        boolean keepAlive = false;
        File pidFile = null;
        int processGroupId = -1;
        long deadlineNanos = 0L;
        try {
            File directory = resolveExecDirectory(cwd);
            if (!directory.isDirectory()) {
                return execFailure(
                        command,
                        directory.getAbsolutePath(),
                        "Working directory does not exist or is not a directory",
                        started,
                        callCount);
            }

            pidFile = File.createTempFile("mcpocket-proc-", ".pid", context.getCacheDir());
            String wrappedCommand = "printf '%s' $$ > "
                    + shellQuote(pidFile.getAbsolutePath())
                    + "; "
                    + command;
            ProcessBuilder builder = new ProcessBuilder(
                    "/system/bin/toybox",
                    "setsid",
                    "/system/bin/sh",
                    "-c",
                    wrappedCommand);
            builder.directory(directory);

            if (env != null) {
                Iterator<String> keys = env.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    builder.environment().put(key, env.getString(key));
                }
            }

            deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            process = builder.start();
            long setupBudgetMs = Math.max(1L, Math.min(750L,
                    TimeUnit.NANOSECONDS.toMillis(ProcessExecution.remainingNanos(deadlineNanos))));
            processGroupId = waitForProcessGroupId(pidFile, setupBudgetMs);
            stdoutCapture = new StreamCapture(process.getInputStream(), maxOutputBytes);
            stderrCapture = new StreamCapture(process.getErrorStream(), maxOutputBytes);
            stdoutThread = new Thread(stdoutCapture, "mcpocket-exec-stdout");
            stderrThread = new Thread(stderrCapture, "mcpocket-exec-stderr");
            stdoutThread.setDaemon(true);
            stderrThread.setDaemon(true);
            stdoutThread.start();
            stderrThread.start();

            final Process managedProcess = process;
            final int managedGroupId = processGroupId;
            execution = new ProcessExecution(process, stdin.getBytes(StandardCharsets.UTF_8),
                    deadlineNanos, background,
                    force -> terminateProcessGroup(managedProcess, managedGroupId, force));

            if (background) {
                String sessionId = "proc-" + UUID.randomUUID();
                ProcessSession session = new ProcessSession(
                        sessionId,
                        command,
                        directory.getAbsolutePath(),
                        processGroupId,
                        process,
                        stdoutCapture,
                        stderrCapture,
                        stdoutThread,
                        stderrThread,
                        execution,
                        started);
                rememberProcessSession(session);
                recordExec(command, callCount, "background " + sessionId);
                JSONObject result = processSessionResult(session, callCount);
                keepAlive = true;
                return result;
            }

            execution.await();
            boolean timedOut = execution.timedOut();

            joinCapture(stdoutThread);
            joinCapture(stderrThread);

            int exitCode = process.isAlive() ? -1 : process.exitValue();
            String resultLabel = timedOut ? "timed out" : "exit " + exitCode;
            recordExec(command, callCount, resultLabel);

            return new JSONObject()
                    .put("command", command)
                    .put("shell", "/system/bin/sh")
                    .put("cwd", directory.getAbsolutePath())
                    .put("executed", true)
                    .put("background", false)
                    .put("timedOut", timedOut)
                    .put("stdinState", execution.stdinState())
                    .put("stdinError", execution.stdinError())
                    .put("error", execution.error().isEmpty() ? JSONObject.NULL : execution.error())
                    .put("exitCode", exitCode)
                    .put("stdout", stdoutCapture == null ? "" : stdoutCapture.text())
                    .put("stderr", stderrCapture == null ? "" : stderrCapture.text())
                    .put("stdoutTruncated", stdoutCapture != null && stdoutCapture.truncated())
                    .put("stderrTruncated", stderrCapture != null && stderrCapture.truncated())
                    .put("durationMs", SystemClock.elapsedRealtime() - started)
                    .put("timestamp", Instant.now().toString())
                    .put("toolCallCount", callCount);
        } catch (Exception error) {
            if (error instanceof InterruptedException) Thread.currentThread().interrupt();
            recordExec(command, callCount, error.getClass().getSimpleName());
            return execFailure(
                    command,
                    cwd,
                    error.getClass().getSimpleName() + ": " + error.getMessage(),
                    started,
                    callCount)
                    .put("timedOut", process != null && deadlineNanos != 0L
                            && ProcessExecution.remainingNanos(deadlineNanos) == 0L);
        } finally {
            if (pidFile != null) {
                pidFile.delete();
            }
            if (process != null && !keepAlive) {
                if (execution != null) {
                    if (process.isAlive() || !execution.inputFinished()) execution.stop(true);
                } else {
                    // No stdin writer exists yet. Kill before closing any pipe.
                    terminateProcessGroup(process, processGroupId, true);
                    closeQuietly(process.getOutputStream());
                }
                closeQuietly(process.getInputStream());
                closeQuietly(process.getErrorStream());
            }
        }
    }

    JSONObject readProcessOutput(JSONObject arguments, long callCount) throws JSONException {
        String sessionId = arguments.optString("sessionId", "");
        return PagedOutput.process(processSessionResult(requireProcessSession(sessionId), callCount), arguments);
    }

    JSONObject killProcessSession(JSONObject arguments, long callCount) throws JSONException {
        String sessionId = arguments.optString("sessionId", "");
        boolean force = arguments.optBoolean("force", false);
        ProcessSession session = requireProcessSession(sessionId);
        boolean wasRunning = session.process.isAlive() || !session.execution.inputFinished();
        if (wasRunning) {
            terminateProcessGroup(session, force);
        }
        JSONObject result = processSessionResult(session, callCount);
        result.put("stopRequested", wasRunning);
        result.put("force", force);
        recordExec(session.command, callCount, "stopped " + sessionId);
        return result;
    }

    JSONObject workspaceInfo(long callCount) throws JSONException {
        File root = workspaceRoot();
        StatFs storage = new StatFs(root.getAbsolutePath());
        JSONArray runtimes = new JSONArray();
        String[] candidates = {"sh", "toybox", "git", "node", "npm", "python3", "python", "java"};
        for (String candidate : candidates) {
            String executable = findExecutable(candidate);
            if (executable != null) {
                runtimes.put(new JSONObject()
                        .put("name", candidate)
                        .put("path", executable));
            }
        }
        return new JSONObject()
                .put("root", root.getAbsolutePath())
                .put("privateAppStorage", true)
                .put("relativeExecCwd", true)
                .put("backgroundProcesses", true)
                .put("freeBytes", storage.getAvailableBytes())
                .put("totalBytes", storage.getTotalBytes())
                .put("detectedExecutables", runtimes)
                .put("toolCallCount", callCount);
    }

    JSONObject workspaceList(JSONObject arguments, long callCount) throws JSONException {
        String path = arguments.optString("path", ".");
        int maxDepth = arguments.optInt("maxDepth", 2);
        int maxEntries = arguments.optInt("maxEntries", 500);
        try {
            File target = resolveWorkspacePath(path);
            if (!target.exists()) {
                throw new CommandRuntime.CommandInputException("Workspace path does not exist: " + path);
            }
            if (!target.isDirectory()) {
                throw new CommandRuntime.CommandInputException("Workspace path is not a directory: " + path);
            }
            JSONArray entries = new JSONArray();
            boolean truncated = appendWorkspaceEntries(target, maxDepth, maxEntries, entries);
            return new JSONObject()
                    .put("path", workspaceRelativePath(target))
                    .put("entries", entries)
                    .put("count", entries.length())
                    .put("truncated", truncated)
                    .put("toolCallCount", callCount);
        } catch (IOException error) {
            throw new CommandRuntime.CommandInputException("Invalid workspace path: " + error.getMessage());
        }
    }

    JSONObject workspaceReadFile(JSONObject arguments, long callCount) throws JSONException {
        String path = arguments.optString("path", "");
        try {
            File target = resolveWorkspacePath(path);
            if (!target.isFile()) throw new CommandRuntime.CommandInputException("Workspace file does not exist: " + path);
            return PagedOutput.file(target, arguments).put("path", workspaceRelativePath(target)).put("toolCallCount", callCount);
        } catch (IOException error) {
            throw new CommandRuntime.CommandInputException("Unable to read workspace file: " + error.getMessage());
        }
    }

    JSONObject workspaceWriteFile(JSONObject arguments, long callCount) throws JSONException {
        String path = arguments.optString("path", "");
        String content = arguments.optString("content", "");
        boolean append = arguments.optBoolean("append", false);
        boolean createParents = arguments.optBoolean("createParents", true);
        try {
            File target = resolveWorkspacePath(path);
            File parent = target.getParentFile();
            if (parent != null && !parent.isDirectory()) {
                if (!createParents || (!parent.mkdirs() && !parent.isDirectory())) {
                    throw new CommandRuntime.CommandInputException(
                            "Workspace parent directory does not exist: " + workspaceRelativePath(parent));
                }
            }
            byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
            long sizeBytes = WorkspaceFileWriter.write(target, bytes, append);
            return new JSONObject()
                    .put("path", workspaceRelativePath(target))
                    .put("bytesWritten", bytes.length)
                    .put("sizeBytes", sizeBytes)
                    .put("append", append)
                    .put("toolCallCount", callCount);
        } catch (IOException error) {
            throw new CommandRuntime.CommandInputException("Unable to write workspace file: " + error.getMessage());
        }
    }

    JSONObject nodeStart(JSONObject arguments, long callCount) throws JSONException {
        String entryPath = arguments.optString("entry", "");
        try {
            File entry = resolveWorkspacePath(entryPath);
            if (!entry.isFile()) {
                throw new CommandRuntime.CommandInputException("Node entry does not exist: " + entryPath);
            }

            if (findNodeRuntimePid() > 0) {
                JSONObject current = nodeStatus(callCount);
                current.put("started", false).put("alreadyRunning", true);
                return current;
            }

            File cwd = entry.getParentFile();
            Intent intent = new Intent(context, NodeRuntimeService.class)
                    .setAction(NodeRuntimeService.ACTION_START)
                    .putExtra(NodeRuntimeService.EXTRA_ENTRY, entry.getAbsolutePath())
                    .putExtra(NodeRuntimeService.EXTRA_CWD, cwd.getAbsolutePath());
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent);
            } else {
                context.startService(intent);
            }

            return new JSONObject()
                    .put("started", true)
                    .put("alreadyRunning", false)
                    .put("status", "starting")
                    .put("running", true)
                    .put("entry", workspaceRelativePath(entry))
                    .put("cwd", workspaceRelativePath(cwd))
                    .put("runtime", "nodejs-mobile")
                    .put("nodeVersion", "18.20.4")
                    .put("toolCallCount", callCount);
        } catch (IOException error) {
            throw new CommandRuntime.CommandInputException("Invalid Node entry: " + error.getMessage());
        }
    }

    private DevWorkbench developmentWorkbench;
    JSONObject development(JSONObject arguments, long callCount) throws JSONException {
        try {
            synchronized (this) {
                if (developmentWorkbench == null) developmentWorkbench = new DevWorkbench(context);
            }
            return developmentWorkbench.call(arguments).put("toolCallCount", callCount);
        } catch (Exception error) {
            return new JSONObject().put("isError",true).put("error",error.getMessage() == null ? error.toString() : error.getMessage());
        }
    }

    JSONObject nodeStatus(long callCount) throws JSONException {
        JSONObject state = NodeRuntimeState.read(context);
        boolean stateClaimedRunning = state.optBoolean("running", false);
        int pid = findNodeRuntimePid();
        boolean running = pid > 0;

        state.put("running", running)
                .put("runtime", "nodejs-mobile")
                .put("nodeVersion", "18.20.4")
                .put("toolCallCount", callCount);
        if (running) {
            state.put("pid", pid);
            if (!"starting".equals(state.optString("status"))) {
                state.put("status", "running");
            }
        } else if (stateClaimedRunning) {
            state.put("status", "stopped");
        }
        return state;
    }

    JSONObject nodeStop(JSONObject arguments, long callCount) throws JSONException {
        boolean force = arguments.optBoolean("force", false);
        int pid = findNodeRuntimePid();
        boolean wasRunning = pid > 0;

        if (wasRunning) {
            try {
                Os.kill(pid, force ? OsConstants.SIGKILL : OsConstants.SIGTERM);
            } catch (Exception error) {
                return new JSONObject()
                        .put("stopped", false)
                        .put("wasRunning", true)
                        .put("pid", pid)
                        .put("error", error.getClass().getSimpleName() + ": " + error.getMessage())
                        .put("toolCallCount", callCount);
            }

            long deadline = SystemClock.elapsedRealtime() + 1000L;
            while (findNodeRuntimePid() > 0 && SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(25L);
            }

            int remainingPid = findNodeRuntimePid();
            if (remainingPid > 0 && !force) {
                try {
                    Os.kill(remainingPid, OsConstants.SIGKILL);
                } catch (Exception ignored) {
                }
            }
        }

        JSONObject stopped = new JSONObject()
                .put("status", "stopped")
                .put("running", false)
                .put("stopped", true)
                .put("wasRunning", wasRunning)
                .put("force", force)
                .put("runtime", "nodejs-mobile")
                .put("nodeVersion", "18.20.4")
                .put("completedAt", Instant.now().toString())
                .put("toolCallCount", callCount);
        NodeRuntimeState.write(context, stopped);
        return stopped;
    }

    File workspaceRoot() {
        File root = new File(context.getFilesDir(), "workspaces");
        if (!root.isDirectory() && !root.mkdirs() && !root.isDirectory()) {
            throw new IllegalStateException("Unable to create PickPico workspace root");
        }
        return root;
    }

    private int findNodeRuntimePid() {
        ActivityManager activityManager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        if (activityManager == null) {
            return -1;
        }
        List<ActivityManager.RunningAppProcessInfo> processes = activityManager.getRunningAppProcesses();
        if (processes == null) {
            return -1;
        }

        String expectedProcessName = context.getPackageName() + ":node";
        for (ActivityManager.RunningAppProcessInfo process : processes) {
            if (expectedProcessName.equals(process.processName)) {
                return process.pid;
            }
        }
        return -1;
    }

    private File resolveExecDirectory(String cwd) throws IOException {
        if (cwd == null || cwd.isEmpty() || ".".equals(cwd)) {
            return workspaceRoot().getCanonicalFile();
        }
        File requested = new File(cwd);
        if (requested.isAbsolute()) {
            return requested.getCanonicalFile();
        }
        return resolveWorkspacePath(cwd);
    }

    private File resolveWorkspacePath(String path) throws IOException {
        File root = workspaceRoot().getCanonicalFile();
        String relative = path == null || path.isEmpty() ? "." : path;
        File candidate = new File(root, relative).getCanonicalFile();
        String rootPath = root.getPath();
        String candidatePath = candidate.getPath();
        if (!candidatePath.equals(rootPath)
                && !candidatePath.startsWith(rootPath + File.separator)) {
            throw new CommandRuntime.CommandInputException("Workspace path escapes the workspace root: " + relative);
        }
        return candidate;
    }

    private String workspaceRelativePath(File file) throws IOException {
        File root = workspaceRoot().getCanonicalFile();
        File canonical = file.getCanonicalFile();
        String rootPath = root.getPath();
        String candidatePath = canonical.getPath();
        if (candidatePath.equals(rootPath)) {
            return ".";
        }
        if (!candidatePath.startsWith(rootPath + File.separator)) {
            throw new CommandRuntime.CommandInputException("Path is outside the workspace root");
        }
        return candidatePath.substring(rootPath.length() + 1).replace(File.separatorChar, '/');
    }

    private boolean appendWorkspaceEntries(
            File directory,
            int maxDepth,
            int maxEntries,
            JSONArray entries) throws IOException, JSONException {
        return appendWorkspaceEntries(directory, 0, maxDepth, maxEntries, entries);
    }

    private boolean appendWorkspaceEntries(
            File directory,
            int depth,
            int maxDepth,
            int maxEntries,
            JSONArray entries) throws IOException, JSONException {
        File[] children = directory.listFiles();
        if (children == null) {
            return false;
        }
        Arrays.sort(children, (left, right) -> left.getName().compareToIgnoreCase(right.getName()));
        for (File child : children) {
            if (entries.length() >= maxEntries) {
                return true;
            }
            File canonical = child.getCanonicalFile();
            String relative;
            try {
                relative = workspaceRelativePath(canonical);
            } catch (CommandRuntime.CommandInputException ignored) {
                continue;
            }
            entries.put(new JSONObject()
                    .put("path", relative)
                    .put("name", child.getName())
                    .put("type", canonical.isDirectory() ? "directory" : "file")
                    .put("sizeBytes", canonical.isFile() ? canonical.length() : 0L)
                    .put("modifiedEpochMs", canonical.lastModified()));
            if (canonical.isDirectory() && depth < maxDepth) {
                if (appendWorkspaceEntries(canonical, depth + 1, maxDepth, maxEntries, entries)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String findExecutable(String name) {
        String path = System.getenv("PATH");
        if (path == null || path.isEmpty()) {
            path = "/system/bin:/system/xbin";
        }
        for (String directory : path.split(":")) {
            if (directory.isEmpty()) {
                continue;
            }
            File candidate = new File(directory, name);
            if (candidate.isFile() && candidate.canExecute()) {
                return candidate.getAbsolutePath();
            }
        }
        return null;
    }

    private synchronized void rememberProcessSession(ProcessSession session) {
        Iterator<Map.Entry<String, ProcessSession>> iterator = processSessions.entrySet().iterator();
        while (processSessions.size() >= MAX_PROCESS_SESSIONS && iterator.hasNext()) {
            ProcessSession candidate = iterator.next().getValue();
            if (!candidate.process.isAlive()) {
                if (!candidate.execution.inputFinished()) candidate.execution.stop(true);
                iterator.remove();
            }
        }
        if (processSessions.size() >= MAX_PROCESS_SESSIONS) {
            session.execution.stop(true);
            throw new CommandRuntime.CommandInputException(
                    "Too many running PickPico process sessions; stop one before starting another");
        }
        processSessions.put(session.sessionId, session);
    }

    private synchronized ProcessSession requireProcessSession(String sessionId) {
        ProcessSession session = processSessions.get(sessionId);
        if (session == null) {
            throw new CommandRuntime.CommandInputException("Unknown process session: " + sessionId);
        }
        return session;
    }

    private JSONObject processSessionResult(ProcessSession session, long callCount) throws JSONException {
        boolean running = session.process.isAlive();
        if (!running) {
            try {
                joinCapture(session.stdoutThread);
                joinCapture(session.stderrThread);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            }
        }
        JSONObject result = new JSONObject()
                .put("sessionId", session.sessionId)
                .put("command", session.command)
                .put("shell", "/system/bin/sh")
                .put("cwd", session.cwd)
                .put("background", true)
                .put("status", running ? "running" : "exited")
                .put("running", running)
                .put("timedOut", session.execution.timedOut())
                .put("stdinState", session.execution.stdinState())
                .put("stdinError", session.execution.stdinError())
                .put("error", session.execution.error().isEmpty() ? JSONObject.NULL : session.execution.error())
                .put("stdout", session.stdout.text())
                .put("stderr", session.stderr.text())
                .put("stdoutTruncated", session.stdout.truncated())
                .put("stderrTruncated", session.stderr.truncated())
                .put("durationMs", SystemClock.elapsedRealtime() - session.startedElapsed)
                .put("startedAt", session.startedAt)
                .put("toolCallCount", callCount);
        if (!running) {
            try {
                result.put("exitCode", session.process.exitValue());
            } catch (IllegalThreadStateException ignored) {
                result.put("exitCode", JSONObject.NULL);
            }
        } else {
            result.put("exitCode", JSONObject.NULL);
        }
        return result;
    }

    synchronized void stopAllProcessSessions() {
        for (ProcessSession session : processSessions.values()) {
            if (session.process.isAlive() || !session.execution.inputFinished()) {
                terminateProcessGroup(session, true);
            }
        }
        processSessions.clear();
    }

    private static void terminateProcessGroup(ProcessSession session, boolean force) {
        session.execution.stop(force);
    }

    private static void terminateProcessGroup(Process process, int processGroupId, boolean force) {
        int signal = force ? OsConstants.SIGKILL : OsConstants.SIGTERM;
        try {
            if (processGroupId > 0) {
                Os.kill(-processGroupId, signal);
            } else if (force) {
                process.destroyForcibly();
            } else {
                process.destroy();
            }
        } catch (Exception ignored) {
            if (force) {
                process.destroyForcibly();
            } else {
                process.destroy();
            }
        }

        try {
            process.waitFor(750L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }

        if (process.isAlive()) {
            try {
                if (processGroupId > 0) {
                    Os.kill(-processGroupId, OsConstants.SIGKILL);
                } else {
                    process.destroyForcibly();
                }
            } catch (Exception ignored) {
                process.destroyForcibly();
            }
            try {
                process.waitFor(750L, TimeUnit.MILLISECONDS);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static int waitForProcessGroupId(File pidFile, long timeoutMs) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (pidFile.isFile() && pidFile.length() > 0L) {
                String text = readProcessOutput(new FileInputStream(pidFile), 64).trim();
                if (!text.isEmpty()) {
                    int pid = Integer.parseInt(text);
                    if (pid > 0) {
                        return pid;
                    }
                }
            }
            Thread.sleep(10L);
        }
        throw new IOException("Timed out waiting for process group ID");
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\"'\"'") + "'";
    }

    private static List<String> commandArgv(String command) {
        switch (command) {
            case "identity":
                return Collections.singletonList("/system/bin/id");
            case "kernel":
                return Arrays.asList("/system/bin/uname", "-a");
            case "model_property":
                return Arrays.asList("/system/bin/getprop", "ro.product.model");
            case "data_disk":
                return Arrays.asList("/system/bin/df", "-h", "/data");
            default:
                return null;
        }
    }

    void recordExec(String command, long callCount, String result) {
        String summary = "exec #" + callCount + ": " + abbreviate(command, 80) + " (" + result + ")";
        context.getSharedPreferences(McpNodeService.PREFS, Context.MODE_PRIVATE).edit()
                .putString(McpNodeService.KEY_RECENT, summary + "\n" + Instant.now())
                .putLong(McpNodeService.KEY_CALL_COUNT, callCount)
                .apply();
    }

    private static JSONObject execFailure(
            String command,
            String cwd,
            String error,
            long started,
            long callCount) throws JSONException {
        return new JSONObject()
                .put("command", command)
                .put("shell", "/system/bin/sh")
                .put("cwd", cwd.isEmpty() ? JSONObject.NULL : cwd)
                .put("executed", false)
                .put("timedOut", false)
                .put("error", error)
                .put("durationMs", SystemClock.elapsedRealtime() - started)
                .put("timestamp", Instant.now().toString())
                .put("toolCallCount", callCount);
    }

    private static void joinCapture(Thread thread) throws InterruptedException {
        if (thread != null) {
            thread.join(250L);
        }
    }

    private static void closeQuietly(java.io.Closeable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (IOException ignored) {
        }
    }

    private static final class ProcessSession {
        final String sessionId;
        final String command;
        final String cwd;
        final int processGroupId;
        final Process process;
        final StreamCapture stdout;
        final StreamCapture stderr;
        final Thread stdoutThread;
        final Thread stderrThread;
        final ProcessExecution execution;
        final long startedElapsed;
        final String startedAt;

        ProcessSession(
                String sessionId,
                String command,
                String cwd,
                int processGroupId,
                Process process,
                StreamCapture stdout,
                StreamCapture stderr,
                Thread stdoutThread,
                Thread stderrThread,
                ProcessExecution execution,
                long startedElapsed) {
            this.sessionId = sessionId;
            this.command = command;
            this.cwd = cwd;
            this.processGroupId = processGroupId;
            this.process = process;
            this.stdout = stdout;
            this.stderr = stderr;
            this.stdoutThread = stdoutThread;
            this.stderrThread = stderrThread;
            this.execution = execution;
            this.startedElapsed = startedElapsed;
            this.startedAt = Instant.now().toString();
        }
    }

    private static final class StreamCapture implements Runnable {
        private final InputStream input;
        private final int maxBytes;
        private final ByteArrayOutputStream captured = new ByteArrayOutputStream();
        private volatile boolean truncated;

        StreamCapture(InputStream input, int maxBytes) {
            this.input = input;
            this.maxBytes = maxBytes;
        }

        @Override
        public void run() {
            byte[] buffer = new byte[4096];
            try {
                int read;
                while ((read = input.read(buffer)) >= 0) {
                    int remaining = maxBytes - captured.size();
                    if (remaining > 0) {
                        int accepted = Math.min(read, remaining);
                        captured.write(buffer, 0, accepted);
                        if (accepted < read) {
                            truncated = true;
                        }
                    } else if (read > 0) {
                        truncated = true;
                    }
                }
            } catch (IOException ignored) {
            }
        }

        String text() {
            try {
                return StandardCharsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.IGNORE)
                        .decode(java.nio.ByteBuffer.wrap(captured.toByteArray())).toString();
            } catch (java.nio.charset.CharacterCodingException impossible) { return ""; }
        }

        boolean truncated() {
            return truncated;
        }
    }

    private static String readProcessOutput(InputStream input, int maxBytes) throws Exception {
        try (InputStream closeable = input; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[1024];
            int total = 0;
            int read;
            while ((read = closeable.read(buffer)) >= 0) {
                int accepted = Math.min(read, maxBytes - total);
                if (accepted > 0) {
                    output.write(buffer, 0, accepted);
                    total += accepted;
                }
                if (total >= maxBytes) {
                    break;
                }
            }
            return output.toString(StandardCharsets.UTF_8.name());
        }
    }

    static String abbreviate(String value, int maxLength) {
        if (value.length() <= maxLength) {
            return value;
        }
        return value.substring(0, maxLength - 1) + "…";
    }
}
