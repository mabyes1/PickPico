package com.mcpocket.poc;

import static org.junit.Assert.fail;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.Test;

/**
 * Structure rules that a source scan can check. Code that broke a rule before the test
 * existed is listed in structure-baseline.txt; that list may only shrink.
 */
public final class StructureRulesTest {
    private static final Path SRC = Paths.get("src");
    private static final Path BASELINE = Paths.get("src/test/resources/structure-baseline.txt");
    private static final String BASELINE_NAME = "app/src/test/resources/structure-baseline.txt";
    private static final int LINE_LIMIT = 1500;
    private static final int LINE_SLACK = 20;

    /** Comments, char literals and string literals, so ids inside comments are skipped. */
    private static final Pattern TOKEN = Pattern.compile(
            "//[^\\n]*+|/\\*.*?\\*/|'[^'\\\\\\n]*+(?:\\\\.[^'\\\\\\n]*+)*+'|\"[^\"\\\\\\n]*+(?:\\\\.[^\"\\\\\\n]*+)*+\"",
            Pattern.DOTALL);
    /** case "id", x.equals("id"), set.contains("id"), map.put("id", ...), list.add("id"). */
    private static final Pattern BRANCH_BEFORE = Pattern.compile(
            "(?:\\bcase\\s*|\\.\\s*(?:equals|equalsIgnoreCase|startsWith|contains|put|add)\\s*\\(\\s*)$");
    /** "id".equals(x). */
    private static final Pattern BRANCH_AFTER = Pattern.compile("^\\s*\\.\\s*(?:equals|equalsIgnoreCase)\\s*\\(");
    /** "id", "id" inside an array, varargs or collection literal. */
    private static final Pattern LIST_SEPARATOR = Pattern.compile("\\s*,\\s*");

    @Test public void capabilityIdsAreOnlyBranchedOnInCapabilityCatalog() throws IOException {
        Set<String> ids = CapabilityCatalog.ids();
        Map<String, List<String>> found = new TreeMap<>();
        for (Path file : javaFiles(SRC.resolve("main/java"))) {
            String name = file.getFileName().toString();
            if (name.equals("CapabilityCatalog.java")) continue;
            String source = read(file);
            for (int[] site : idBranches(source, ids)) {
                String id = source.substring(site[0] + 1, site[1] - 1);
                found.computeIfAbsent(name + " " + id, key -> new ArrayList<>())
                        .add(name + ":" + lineNumber(source, site[0]) + "  " + lineAt(source, site[0]));
            }
        }
        Map<String, Integer> baseline = baseline("id");
        List<String> added = new ArrayList<>();
        List<String> stale = new ArrayList<>();
        for (String key : union(found.keySet(), baseline.keySet())) {
            List<String> sites = found.getOrDefault(key, Collections.emptyList());
            int allowed = baseline.getOrDefault(key, 0);
            if (sites.size() > allowed) {
                added.add(key + ": " + sites.size() + " found, baseline allows " + allowed);
                for (String site : sites) added.add("    " + site);
            } else if (sites.size() < allowed) {
                stale.add(sites.isEmpty() ? "delete line: id " + key + " " + allowed
                        : "change to:   id " + key + " " + sites.size());
            }
        }
        StringBuilder message = new StringBuilder();
        if (!added.isEmpty()) {
            message.append("Capability id used in switch/equals/an id list outside CapabilityCatalog:\n")
                    .append(String.join("\n", added))
                    .append("\nPut a per-capability property in a CapabilityCatalog.Spec field (plus builder method)"
                            + " and read it with CapabilityCatalog.find(id). Put per-capability behaviour in the"
                            + " handler registered in CommandRuntime (a McpToolActions method or its own class)."
                            + " Do not raise the baseline to make this pass.\n");
        }
        if (!stale.isEmpty()) {
            // Fewer violations is progress, never a failure; tightening the baseline is optional.
            System.out.println("Fewer capability-id branches than " + BASELINE_NAME + " allows; you may tighten it:\n    "
                    + String.join("\n    ", stale));
        }
        if (message.length() > 0) fail(message.toString());
    }

    @Test public void filesOverLineLimitDoNotGrow() throws IOException {
        Map<String, Integer> baseline = baseline("lines");
        Map<String, Integer> actual = new TreeMap<>();
        for (Path root : new Path[] {SRC.resolve("main/java"), SRC.resolve("test/java")}) {
            for (Path file : javaFiles(root)) {
                actual.put(SRC.relativize(file).toString().replace('\\', '/'),
                        Files.readAllLines(file, StandardCharsets.UTF_8).size());
            }
        }
        List<String> problems = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        for (String path : union(actual.keySet(), baseline.keySet())) {
            Integer lines = actual.get(path);
            Integer allowed = baseline.get(path);
            if (allowed == null) {
                if (lines > LINE_LIMIT) {
                    problems.add(path + " has " + lines + " lines (limit " + LINE_LIMIT + "). Move the new logic into"
                            + " a new class and call it from here.");
                }
            } else if (lines == null || lines <= LINE_LIMIT) {
                notes.add(path + (lines == null ? " no longer exists" : " is no longer over " + LINE_LIMIT + " lines")
                        + "; you may delete line `lines " + path + " " + allowed + "` from " + BASELINE_NAME + ".");
            } else if (lines > allowed + LINE_SLACK) {
                problems.add(path + " grew to " + lines + " lines (baseline " + allowed + ", slack " + LINE_SLACK
                        + "). It is over " + LINE_LIMIT + " lines: move the new logic into a new class and call it"
                        + " from here. Do not raise the baseline to make this pass.");
            } else if (lines < allowed - LINE_SLACK) {
                notes.add(path + " shrank to " + lines + " lines; you may lower its baseline in " + BASELINE_NAME
                        + " to `lines " + path + " " + lines + "`.");
            }
        }
        // Shrinking is progress, never a failure; only growth past the baseline fails.
        if (!notes.isEmpty()) System.out.println(String.join("\n", notes));
        if (!problems.isEmpty()) fail(String.join("\n", problems));
    }

    /** [start, end) of each string literal that is a capability id used as a branch or list key. */
    private static List<int[]> idBranches(String source, Set<String> ids) {
        List<int[]> sites = new ArrayList<>();
        Matcher token = TOKEN.matcher(source);
        int[] previous = null;
        boolean previousRecorded = false;
        while (token.find()) {
            if (source.charAt(token.start()) != '"') {
                previous = null;
                continue;
            }
            int[] site = {token.start(), token.end()};
            if (!ids.contains(source.substring(site[0] + 1, site[1] - 1))) {
                previous = null;
                continue;
            }
            boolean listed = previous != null
                    && LIST_SEPARATOR.matcher(source.substring(previous[1], site[0])).matches();
            if (listed && !previousRecorded) sites.add(previous);
            boolean branch = listed
                    || BRANCH_BEFORE.matcher(source.substring(Math.max(0, site[0] - 40), site[0])).find()
                    || BRANCH_AFTER.matcher(source.substring(site[1], Math.min(source.length(), site[1] + 40))).find();
            if (branch) sites.add(site);
            previous = site;
            previousRecorded = branch;
        }
        return sites;
    }

    /** Baseline entries of one kind: "kind key... count" with the count last. */
    private static Map<String, Integer> baseline(String kind) throws IOException {
        Map<String, Integer> entries = new TreeMap<>();
        for (String line : Files.readAllLines(BASELINE, StandardCharsets.UTF_8)) {
            String[] parts = line.trim().split("\\s+");
            if (parts.length < 3 || !parts[0].equals(kind)) continue;
            String key = String.join(" ", Arrays.asList(parts).subList(1, parts.length - 1));
            entries.put(key, Integer.parseInt(parts[parts.length - 1]));
        }
        return entries;
    }

    private static List<Path> javaFiles(Path root) throws IOException {
        try (Stream<Path> files = Files.walk(root)) {
            return files.filter(file -> file.toString().endsWith(".java")).sorted().collect(Collectors.toList());
        }
    }

    private static String read(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    private static Set<String> union(Set<String> a, Set<String> b) {
        Set<String> all = new TreeSet<>(a);
        all.addAll(b);
        return all;
    }

    private static int lineNumber(String source, int offset) {
        int line = 1;
        for (int i = 0; i < offset; i++) if (source.charAt(i) == '\n') line++;
        return line;
    }

    private static String lineAt(String source, int offset) {
        int start = source.lastIndexOf('\n', offset) + 1;
        int end = source.indexOf('\n', offset);
        return source.substring(start, end < 0 ? source.length() : end).trim();
    }
}
