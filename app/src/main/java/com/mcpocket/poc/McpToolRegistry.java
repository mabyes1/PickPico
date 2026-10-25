package com.mcpocket.poc;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Pure-Java registry for MCP tool metadata, validation, and dispatch. */
final class McpToolRegistry {
    static final String PROFILE_THIN = "thin-v1";

    private static final Set<String> THIN_TOOLS = new HashSet<>();

    static {
        THIN_TOOLS.add("server_info");
        THIN_TOOLS.add("capability_search");
        THIN_TOOLS.add("capability_list");
        THIN_TOOLS.add("capability_status");
        THIN_TOOLS.add("policy_status");
        THIN_TOOLS.add("command_run");
        THIN_TOOLS.add("command_status");
        THIN_TOOLS.add("task_runtime_info");
        THIN_TOOLS.add("task_create");
        THIN_TOOLS.add("caller_register");
        THIN_TOOLS.add("task_update");
        THIN_TOOLS.add("task_status");
        THIN_TOOLS.add("dev");
    }
    private interface Handler {
        JSONObject call(JSONObject arguments, long callCount) throws JSONException;
    }

    private static final class Tool {
        final String name;
        final String description;
        final JSONObject inputSchema;
        final Handler handler;
        final boolean requiresIdentity;

        Tool(String name, String description, JSONObject inputSchema, Handler handler) {
            this.name = name;
            this.description = description;
            this.inputSchema = inputSchema;
            this.handler = handler;
            this.requiresIdentity = requiresAgent(name);
        }

        JSONObject describe() throws JSONException {
            return new JSONObject()
                    .put("name", name)
                    .put("description", description)
                    .put("inputSchema", inputSchema)
                    .put("annotations", annotations(name));
        }
    }

    private final Map<String, Tool> tools = new LinkedHashMap<>();

    McpToolRegistry(McpToolActions actions) throws JSONException {
        CommandRuntime runtime = new CommandRuntime(actions);
        AgentTaskRuntime tasks = actions.agentTaskRuntime();
        CallerRegistry callers = new CallerRegistry();
        register("dev", "Phone JS projects: files, pure-JS npm packages, run jobs, logs, snapshots and public tunnels. action=info returns setup. Native builds and npm shell scripts are unsupported.",
                DevWorkbench.schema(), (arguments, callCount) -> runtime.execute("dev", arguments, callCount));

        register("caller_register",
                "Optional Pico return button: register a known Android package or HTTPS chat URL, then pass callerId to task_create. Desktop callers use type=remote; destinations are optional.",
                new JSONObject().put("type", "object")
                        .put("properties", new JSONObject()
                                .put("name", new JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 80))
                                .put("type", new JSONObject().put("type", "string").put("enum", new JSONArray().put("app").put("remote")))
                                .put("packageName", new JSONObject().put("type", "string").put("maxLength", 255))
                                .put("returnUrl", new JSONObject().put("type", "string").put("maxLength", 4096)))
                        .put("required", new JSONArray().put("name").put("type"))
                        .put("additionalProperties", false),
                (arguments, callCount) -> callers.register(arguments));

        register(
                "task_runtime_info",
                "Describe PickPico's Agent task runtime, active presentation lease, and current retained task lifecycle state.",
                noArgumentsSchema(),
                (arguments, callCount) -> tasks.info());

        register(
                "task_create",
                "Track work; commands/task updates keep owner authorization active. Display may sleep. Finish with task_update(completed/failed/cancelled).",
                new JSONObject()
                        .put("type", "object")
                        .put("properties", new JSONObject()
                                .put("objective", new JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 4096))
                                .put("title", new JSONObject().put("type", "string").put("maxLength", 160))
                                .put("callerId", new JSONObject().put("type", "string").put("maxLength", 128)
                                        .put("description", "From caller_register; alternative to context.caller."))
                                .put("context", new JSONObject().put("type", "object")
                                        .put("description", "Optional context. caller: {name,type:app|remote,packageName,returnUrl}; use a known package/HTTPS chat URL.")))
                        .put("required", new JSONArray().put("objective").put("agent"))
                        .put("additionalProperties", false),
                (arguments, callCount) -> {
                    JSONObject supplied = new JSONObject(arguments.toString());
                    if (supplied.has("callerId")) {
                        JSONObject context = supplied.optJSONObject("context");
                        if (context == null) context = new JSONObject();
                        if (context.has("caller")) throw new CommandRuntime.CommandInputException("Use callerId or context.caller, not both");
                        context.put("caller", callers.resolve(supplied.optString("callerId", "")));
                        supplied.put("context", context);
                    }
                    return tasks.create(supplied);
                });

        register(
                "task_update",
                "Update or finish a task. Activity renews unlock authorization; terminal states leave other work usable.",
                new JSONObject()
                        .put("type", "object")
                        .put("properties", new JSONObject()
                                .put("taskId", new JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 128))
                                .put("status", new JSONObject().put("type", "string").put("enum", new JSONArray()
                                        .put("created").put("running").put("blocked").put("waiting_human")
                                        .put("completed").put("failed").put("cancelled")))
                                .put("note", new JSONObject().put("type", "string").put("maxLength", 4096)))
                        .put("required", new JSONArray().put("taskId"))
                        .put("additionalProperties", false),
                (arguments, callCount) -> tasks.update(arguments));

        register(
                "task_status",
                "Return one Agent task by ID, or the retained task list when taskId is omitted.",
                new JSONObject()
                        .put("type", "object")
                        .put("properties", new JSONObject()
                                .put("taskId", new JSONObject().put("type", "string").put("maxLength", 128)))
                        .put("additionalProperties", false),
                (arguments, callCount) -> tasks.status(arguments));

        register(
                "command_list",
                "List capability-oriented commands exposed by the PickPico command runtime.",
                noArgumentsSchema(),
                (arguments, callCount) -> runtime.list());

        register(
                "capability_search",
                "Find capabilities by action keywords or exact ID; returns schemas by default. No match: capability_list.",
                capabilitySearchSchema(),
                (arguments, callCount) -> runtime.search(arguments));

        register(
                "capability_list",
                "Complete short capability index and current availability. Get exact parameters with capability_status(id).",
                noArgumentsSchema(),
                (arguments, callCount) -> runtime.execute("capability.list", arguments, callCount));

        register(
                "capability_status",
                "Exact ID: input schema, call template and live setup state. Reuse until schemaVersion changes.",
                CommandRuntime.capabilityStatusSchema(),
                (arguments, callCount) -> runtime.execute("capability.status", arguments, callCount));

        register(
                "policy_status",
                "Return the locally controlled Hyper Mode and Agent approval policy. This tool is read-only.",
                noArgumentsSchema(),
                (arguments, callCount) -> runtime.execute("policy.status", arguments, callCount));

        register(
                "command_run",
                "Execute commandId with arguments. Use direct tools when listed; fetch missing schemas via capability_status(id). Index:" + runtime.dynamicIndex(),
                new JSONObject()
                        .put("type", "object")
                        .put("properties", new JSONObject()
                                .put("commandId", new JSONObject()
                                        .put("type", "string")
                                        .put("minLength", 1)
                                        .put("maxLength", 160)
                                        .put("description", "Exact ID from the index, capability_list or capability_status."))
                                .put("arguments", new JSONObject()
                                        .put("type", "object")
                                        .put("default", new JSONObject())))
                        .put("required", new JSONArray().put("commandId"))
                        .put("additionalProperties", false),
                (arguments, callCount) -> runtime.run(
                        arguments.optString("commandId", ""),
                        arguments.optJSONObject("arguments"),
                        callCount));

        register(
                "command_status",
                "Read a command result by executionId, or short recent summaries when omitted.",
                new JSONObject()
                        .put("type", "object")
                        .put("properties", new JSONObject()
                                .put("executionId", new JSONObject().put("type", "string")))
                        .put("additionalProperties", false),
                (arguments, callCount) -> runtime.status(arguments.optString("executionId", "")));

        register(
                "exec_command",
                "Execute a Linux shell command inside PickPico's Android app sandbox. Relative cwd values resolve below the private workspace root; background=true returns a managed process session.",
                CommandRuntime.execCommandSchema(),
                (arguments, callCount) -> runtime.execute("process.exec", arguments, callCount));

        register(
                "read_output",
                "Read captured stdout/stderr and current status for a background exec_command session.",
                CommandRuntime.processSessionSchema(false),
                (arguments, callCount) -> runtime.execute("process.output", arguments, callCount));

        register(
                "kill_session",
                "Stop a background exec_command process session.",
                CommandRuntime.processSessionSchema(true),
                (arguments, callCount) -> runtime.execute("process.stop", arguments, callCount));

        register(
                "workspace_info",
                "Return PickPico's private workspace root, free storage, execution features, and detected command-line runtimes.",
                noArgumentsSchema(),
                (arguments, callCount) -> runtime.execute("workspace.info", arguments, callCount));

        register(
                "workspace_list",
                "List files and directories below PickPico's private workspace root.",
                CommandRuntime.workspaceListSchema(),
                (arguments, callCount) -> runtime.execute("workspace.list", arguments, callCount));

        register(
                "workspace_read_file",
                "Read one UTF-8 text file below PickPico's private workspace root.",
                CommandRuntime.workspaceReadSchema(),
                (arguments, callCount) -> runtime.execute("workspace.read", arguments, callCount));

        register(
                "workspace_write_file",
                "Write one UTF-8 text file below PickPico's private workspace root.",
                CommandRuntime.workspaceWriteSchema(),
                (arguments, callCount) -> runtime.execute("workspace.write", arguments, callCount));

        register(
                "node_start",
                "Start a workspace JavaScript entry point inside PickPico's isolated Node.js runtime process.",
                CommandRuntime.nodeStartSchema(),
                (arguments, callCount) -> runtime.execute("node.start", arguments, callCount));

        register(
                "node_status",
                "Return the current PickPico Node.js runtime state.",
                noArgumentsSchema(),
                (arguments, callCount) -> runtime.execute("node.status", arguments, callCount));

        register(
                "node_stop",
                "Stop PickPico's isolated Node.js runtime process.",
                CommandRuntime.nodeStopSchema(),
                (arguments, callCount) -> runtime.execute("node.stop", arguments, callCount));

        register(
                "app_update",
                "Download a signed PickPico APK, verify its SHA-256/package/signing certificate/version, then invoke Android's package installer.",
                CommandRuntime.appUpdateSchema(),
                (arguments, callCount) -> runtime.execute("app.update", arguments, callCount));

        register(
                "app_update_check",
                "Check PickPico's update channel and report the latest published version without installing it.",
                CommandRuntime.appUpdateChannelSchema(),
                (arguments, callCount) -> runtime.execute("app.update_check", arguments, callCount));

        register(
                "app_update_latest",
                "Update PickPico to the latest published signed APK without requiring the Agent to supply an APK URL or SHA-256.",
                CommandRuntime.appUpdateChannelSchema(),
                (arguments, callCount) -> runtime.execute("app.update_latest", arguments, callCount));

        register(
                "app_update_status",
                "Return PickPico self-update state and whether Android allows PickPico to request package installs.",
                noArgumentsSchema(),
                (arguments, callCount) -> runtime.execute("app.update_status", arguments, callCount));

        register(
                "server_info",
                "Return safe PickPico node, Android device, endpoint, uptime, and call-count information.",
                noArgumentsSchema(),
                (arguments, callCount) -> runtime.execute("node.info", arguments, callCount));

        register(
                "phone_notify",
                "Post a user-visible Android notification from the Agent.",
                CommandRuntime.phoneNotifySchema(),
                (arguments, callCount) -> runtime.execute("phone.notify", arguments, callCount));

        register(
                "microphone_record",
                "Record mono 16 kHz WAV audio from the Android microphone. Returns native MCP audio content and stores the file in the PickPico workspace.",
                CommandRuntime.microphoneRecordSchema(),
                (arguments, callCount) -> runtime.execute("microphone.record", arguments, callCount));

        register(
                "phone_exec",
                "Run one predefined diagnostic process on the Android phone. Free-form shell and arguments are not accepted.",
                new JSONObject()
                        .put("type", "object")
                        .put("properties", new JSONObject()
                                .put("command", new JSONObject()
                                        .put("type", "string")
                                        .put("enum", new JSONArray()
                                                .put("identity")
                                                .put("kernel")
                                                .put("model_property")
                                                .put("data_disk"))
                                        .put("description", "Predefined diagnostic command to execute.")))
                        .put("required", new JSONArray().put("command"))
                        .put("additionalProperties", false),
                (arguments, callCount) -> {
                    return runtime.execute("process.run", arguments, callCount);
                });

        register(
                "phone_ring",
                "Play a temporary audible ring on the Android phone, or stop it early.",
                new JSONObject()
                        .put("type", "object")
                        .put("properties", new JSONObject()
                                .put("action", new JSONObject()
                                        .put("type", "string")
                                        .put("enum", new JSONArray().put("start").put("stop"))
                                        .put("default", "start"))
                                .put("durationSeconds", new JSONObject()
                                        .put("type", "integer")
                                        .put("minimum", 5)
                                        .put("maximum", 60)
                                        .put("default", 20)))
                        .put("additionalProperties", false),
                (arguments, callCount) -> {
                    return runtime.execute("phone.ring", arguments, callCount);
                });

        // Direct tools share command_run's validation, policy and handlers.
        for (String id : CapabilityIndex.DIRECT) {
            String name = CapabilityIndex.tool(id);
            JSONObject schema = runtime.schema(id);
            Handler handler = (arguments, callCount) -> {
                JSONObject input = new JSONObject(arguments.toString());
                if ("human.help".equals(id) && !input.has("wait")) input.put("wait", false);
                if ("ui.inspect".equals(id) && !input.has("compact")) input.put("compact", true);
                return runtime.execute(id, input, callCount);
            };
            register(name, directDescription(id), schema, handler);
        }
    }

    JSONObject list(boolean modern, String profile) throws JSONException {
        boolean thin = PROFILE_THIN.equals(profile);
        JSONArray resultTools = new JSONArray();
        for (Tool tool : tools.values()) {
            if (thin && !isThinTool(tool.name)) {
                continue;
            }
            resultTools.put(tool.describe());
        }
        JSONObject result = new JSONObject()
                .put("tools", resultTools)
                .put("toolProfile", thin ? PROFILE_THIN : "full")
                .put("toolCount", resultTools.length());
        if (modern) {
            result.put("ttlMs", 0).put("cacheScope", "private");
        }
        return result;
    }

    JSONObject call(JSONObject params, boolean modern, String profile, long callCount) throws JSONException {
        if (params == null) {
            return toolError("Missing tool parameters", modern);
        }
        String name = params.optString("name", "");
        Tool tool = tools.get(name);
        if (tool == null) {
            return toolError("Unknown tool: " + name, modern);
        }
        if (PROFILE_THIN.equals(profile) && !isThinTool(name)) {
            return toolError(
                    "Tool is not exposed by the Thin MCP profile: " + name
                            + ". Use capability_search and command_run instead.",
                    modern);
        }
        JSONObject arguments = params.optJSONObject("arguments");
        if (params.has("arguments") && arguments == null) {
            return inputError(new ToolSchemaValidator.Invalid("arguments", "object"), modern);
        }
        if (arguments == null) {
            arguments = new JSONObject();
        }
        try (AgentIdentity identity = AgentIdentity.enter(
                tool.requiresIdentity ? AgentIdentity.require(arguments) : "")) {
            ToolSchemaValidator.validate(tool.inputSchema, arguments, "arguments");
            JSONObject invocation = new JSONObject(arguments.toString());
            if (tool.requiresIdentity) {
                if ("task_create".equals(name)) invocation.put("agent", AgentIdentity.current());
                else invocation.remove("agent"); // Display metadata is not a capability argument.
            }
            JSONObject structured = tool.handler.call(invocation, callCount);
            JSONObject publicStructured = new JSONObject(structured.toString());
            JSONArray content = publicStructured.optJSONArray("_mcpContent");
            publicStructured.remove("_mcpContent");
            if (content == null) {
                content = new JSONArray().put(new JSONObject()
                        .put("type", "text")
                        .put("text", publicStructured.toString()));
            }
            return new JSONObject()
                    .put("content", content)
                    .put("structuredContent", publicStructured)
                    // command_status can successfully retrieve a failed execution.
                    // Preserve that execution's flags inside structuredContent only.
                    .put("isError", !"command_status".equals(name)
                            && publicStructured.optBoolean("isError", false));
        } catch (ToolSchemaValidator.Invalid error) {
            return inputError(error, modern);
        } catch (ToolInputException | CommandRuntime.CommandInputException
                 | RelayRequestScope.CancelledException error) {
            return toolError(error.getMessage(), modern);
        } catch (Exception error) {
            String message = error.getMessage();
            if (message == null || message.trim().isEmpty()) {
                message = error.getClass().getSimpleName();
            } else {
                message = error.getClass().getSimpleName() + ": " + message;
            }
            return toolError("Tool execution failed: " + message, modern);
        }
    }

    private static boolean isThinTool(String name) {
        if (THIN_TOOLS.contains(name)) return true;
        for (String id : CapabilityIndex.DIRECT) if (CapabilityIndex.tool(id).equals(name)) return true;
        return false;
    }

    private static String directDescription(String id) {
        String text = CapabilityIndex.label(id) + ".";
        if (id.equals("ui.inspect")) return text + " Compact; query/offset filter or page nodes. Missing nodes: screen_capture for visual targeting.";
        if (id.equals("ui.action")) return text + " Use selector from ui_inspect, or point from screen_capture for click/long_click. Global actions take no target.";
        if (id.equals("ui.type")) return text + " Selector: append=false replaces text. Visual: focus the field, capture again, then focused=true and textMode=insert/replace (Android 13+).";
        if (id.equals("ui.scroll")) return text + " Use selector+direction, or swipe from screen_capture; swipe is finger travel in original pixels.";
        if (id.equals("screen.capture")) return text + " Returns original width/height and one-action observationId (60s) when visualActionsAvailable=true; use original pixels for point/swipe, focusedInput for typing.";
        if (id.equals("phone.home")) return text + " May await the owner's system authentication. Do not use when already in the desired app.";
        if (id.equals("human.help")) return text + " Returns requestId immediately by default; use human_help_status to resume. Request only the blocked step.";
        if (id.equals("human.help.status")) return text + " Supports a bounded wait; after a response verify the task state before continuing.";
        if (id.equals("phone.speak")) return text + " May raise very low media volume while respecting silent/DND.";
        if (id.equals("notification.reply")) return text + " Use a real key from notification_list and the intended reply text.";
        return text;
    }

    private static JSONObject annotations(String name) throws JSONException {
        boolean read = java.util.Arrays.asList("server_info", "capability_search", "capability_list", "capability_status", "policy_status",
                "command_status", "command_list", "task_runtime_info", "task_status", "phone_status", "ui_inspect",
                "screen_capture", "notification_list", "app_list", "location_get", "human_help_status", "workspace_info", "workspace_list",
                "workspace_read_file", "node_status", "app_update_status", "app_update_check", "read_output").contains(name);
        boolean local = java.util.Arrays.asList("server_info", "capability_search", "capability_list", "capability_status", "policy_status",
                "command_list", "task_runtime_info", "caller_register", "task_create", "task_update").contains(name);
        JSONObject result = new JSONObject().put("readOnlyHint", read).put("openWorldHint", !local);
        if (!read) result.put("destructiveHint", !java.util.Arrays.asList("caller_register", "task_create", "phone_notify", "camera_capture", "human_help").contains(name));
        return result;
    }

    private static JSONObject inputError(ToolSchemaValidator.Invalid error, boolean modern) throws JSONException {
        JSONObject result = toolError(error.getMessage(), modern);
        result.put("structuredContent", new JSONObject().put("error", new JSONObject()
                .put("code", "INVALID_ARGUMENT").put("field", error.field).put("expected", error.expected)
                .put("message", error.getMessage()).put("retryable", false).put("executionState", "not_started")));
        return result;
    }

    static boolean requiresAgent(String name) {
        // Discovery/status for the task system remain usable before identification.
        // Both the Thin command gateway and legacy direct device tools require it.
        return "dev".equals(name) || "task_create".equals(name) || "command_run".equals(name)
                || (!THIN_TOOLS.contains(name) && !"command_list".equals(name));
    }

    private void register(String name, String description, JSONObject inputSchema, Handler handler) throws JSONException {
        if (tools.containsKey(name)) {
            throw new IllegalArgumentException("Duplicate MCP tool: " + name);
        }
        if (requiresAgent(name)) {
            inputSchema.getJSONObject("properties").put("agent", AgentIdentity.schema());
            JSONArray required = inputSchema.optJSONArray("required");
            if (required == null) required = new JSONArray();
            boolean present = false;
            for (int i = 0; i < required.length(); i++) if ("agent".equals(required.optString(i))) present = true;
            if (!present) required.put("agent");
            inputSchema.put("required", required);
        }
        tools.put(name, new Tool(name, description, inputSchema, handler));
    }

    private static JSONObject noArgumentsSchema() throws JSONException {
        return new JSONObject()
                .put("type", "object")
                .put("properties", new JSONObject())
                .put("additionalProperties", false);
    }

    private static JSONObject capabilitySearchSchema() throws JSONException {
        return new JSONObject()
                .put("type", "object")
                .put("properties", new JSONObject()
                        .put("query", new JSONObject()
                                .put("type", "string")
                                .put("maxLength", 512)
                                .put("description",
                                        "Action keywords in English or Chinese, or exact capability ID. Empty query browses."))
                        .put("category", new JSONObject()
                                .put("type", "string")
                                .put("maxLength", 80)
                                .put("description", "Optional exact capability category filter."))
                        .put("group", new JSONObject()
                                .put("type", "string")
                                .put("enum", new JSONArray().put("core").put("hyper")))
                        .put("availableOnly", new JSONObject()
                                .put("type", "boolean")
                                .put("default", false)
                                .put("description", "False includes disabled/setup-required capabilities."))
                        .put("includeSchema", new JSONObject()
                                .put("type", "boolean")
                                .put("default", true))
                        .put("limit", new JSONObject()
                                .put("type", "integer")
                                .put("minimum", 1)
                                .put("maximum", 20)
                                .put("default", 3)))
                .put("additionalProperties", false);
    }

    private static JSONObject toolError(String message, boolean modern) throws JSONException {
        JSONObject result = new JSONObject()
                .put("content", new JSONArray().put(new JSONObject()
                        .put("type", "text")
                        .put("text", message)))
                .put("isError", true)
                .put("structuredContent", new JSONObject().put("isError", true).put("error", new JSONObject()
                        .put("code", "TOOL_ERROR").put("message", message).put("retryable", false)));
        if (modern) {
            McpProtocol.decorateModern(result);
        }
        return result;
    }

    private static final class ToolInputException extends RuntimeException {
        ToolInputException(String message) {
            super(message);
        }
    }
}
