package com.byteloomlabs.makru.agent.tools;

import com.byteloomlabs.makru.agent.model.ToolDef;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.json.JSONObject;

/**
 * File / build / checkpoint tools the Makru agent may call inside ONE project.
 *
 * <p>Pure Java + org.json, no Android APIs, so it can be unit-tested on a JVM.
 * Every path argument is canonicalized and must stay inside {@code projectRoot};
 * escapes (../, absolute paths, symlinks pointing out) are rejected.
 *
 * <h3>Build evidence from this fork (read 2026-12-21, code only, not device-proven)</h3>
 * <ul>
 *   <li>The IDE itself does NOT build by spawning {@code ./gradlew}. {@code GradleBuildService}
 *       (app/.../services/builder/GradleBuildService.kt) runs tasks such as
 *       {@code :app:assembleDebug} through a separate Gradle Tooling API server process;
 *       a plugin-manager comment even says "Through the tooling server, never ./gradlew:
 *       a second daemon doubles Gradle's memory". So {@link #runBuild()} below is a
 *       deliberate, simpler fallback for the agent: it DOES start a second Gradle daemon
 *       and may be slow / memory-heavy on the phone. It is NOT proven on device yet.
 *       If memory becomes a problem, route run_build through the IDE's tooling service
 *       instead (that needs Android-side wiring, out of scope for this module).</li>
 *   <li>Environment layout comes from common/.../utils/Environment.java:
 *       DEFAULT_ROOT = /data/data/com.byteloomlabs.makru/files, PREFIX = ROOT/usr,
 *       HOME = ROOT/home, JAVA_HOME = PREFIX/lib/jvm/java-21-openjdk,
 *       ANDROID_HOME = HOME/android-sdk, GRADLE_USER_HOME = HOME/.gradle,
 *       BASH_SHELL = PREFIX/bin/bash, PROJECTS_DIR = &lt;external storage&gt;/CodeOnTheGoProjects.
 *       Environment.putEnvironment() sets HOME, ANDROID_HOME, ANDROID_SDK_ROOT,
 *       ANDROID_USER_HOME, JAVA_HOME, GRADLE_USER_HOME, SYSROOT (=PREFIX), PROJECTS.
 *       runBuild mirrors those names, derived from the {@code appFilesDir} passed in
 *       (expected to be the app "files" dir, i.e. DEFAULT_ROOT, containing usr/ and home/).
 *       PATH is set to PREFIX/bin:/system/bin:/system/xbin; the terminal's own PATH
 *       handling (AndroidShellEnvironment) could not be fully traced from source, so
 *       this PATH choice is reasoned, not proven.</li>
 *   <li>Git: no {@code git} binary was found referenced anywhere in the fork's terminal /
 *       bootstrap text sources (bootstrap ships as assets/release/v8/data/common/bootstrap.zip.br,
 *       whose contents were not inspected). What the fork provably has is JGit
 *       (git-core module, org.eclipse.jgit). This class therefore treats a native git
 *       binary as best-effort (usr/bin/git or PATH) and implements a complete zip-snapshot
 *       fallback, which is the path expected to actually run on the phone.</li>
 * </ul>
 */
public class ProjectTools {

    static final int READ_CAP_BYTES = 64 * 1024;
    static final int WRITE_CAP_BYTES = 512 * 1024;
    static final int BUILD_OUTPUT_TAIL_CHARS = 8000;
    static final long BUILD_TIMEOUT_MINUTES = 20;
    private static final int LIST_CAP = 1000;
    private static final int SEARCH_MATCH_CAP = 200;
    private static final long SNAPSHOT_FILE_CAP_BYTES = 20L * 1024 * 1024;
    private static final Set<String> SKIP_DIRS = new HashSet<>(Arrays.asList(
            ".git", "build", ".gradle", ".makru", "node_modules", ".idea", ".cxx"));

    private final File projectRoot;
    private final File appFilesDir;
    private volatile Process currentProcess;

    /** Kills the running build/git process, if any (Stop button). */
    public void cancelCurrentProcess() {
        Process process = currentProcess;
        if (process != null) {
            process.destroyForcibly();
        }
    }

    /**
     * @param projectRoot the project directory (e.g. one folder under
     *                    Environment.PROJECTS_DIR); all tool paths are confined to it
     * @param appFilesDir the app files dir (Environment.DEFAULT_ROOT,
     *                    /data/data/com.byteloomlabs.makru/files) containing usr/ and home/;
     *                    may be null, then build/git fall back to system shell / snapshot
     */
    public ProjectTools(File projectRoot, File appFilesDir) throws IOException {
        if (projectRoot == null) throw new IllegalArgumentException("projectRoot == null");
        this.projectRoot = projectRoot.getCanonicalFile();
        this.appFilesDir = appFilesDir == null ? null : appFilesDir.getCanonicalFile();
    }

    public File getProjectRoot() {
        return projectRoot;
    }

    // ------------------------------------------------------------------ defs

    public List<ToolDef> definitions() {
        List<ToolDef> defs = new ArrayList<>();
        defs.add(new ToolDef("list_files",
                "List files under a project-relative directory (recursive, skips .git/build/.gradle). "
                        + "Path may be empty or '.' for the project root.",
                schema("{\"path\":{\"type\":\"string\",\"description\":\"project-relative directory\"}}", "")));
        defs.add(new ToolDef("read_file",
                "Read a UTF-8 text file inside the project (max 64KB returned, truncation is noted).",
                schema("{\"path\":{\"type\":\"string\"}}", "\"path\"")));
        defs.add(new ToolDef("write_file",
                "Write a whole UTF-8 text file inside the project, creating parent folders. "
                        + "Max 512KB. Always read the file first and write the complete new content.",
                schema("{\"path\":{\"type\":\"string\"},\"content\":{\"type\":\"string\"}}",
                        "\"path\",\"content\"")));
        defs.add(new ToolDef("search_files",
                "Case-insensitive text search across project files (skips binary/.git/build). "
                        + "Returns path:line: text matches.",
                schema("{\"query\":{\"type\":\"string\"}}", "\"query\"")));
        defs.add(new ToolDef("run_build",
                "Build the project with ./gradlew assembleDebug. Returns exit_code and the last "
                        + "part of the output. Slow (can take minutes); call after edits, not repeatedly.",
                schema("{}", "")));
        defs.add(new ToolDef("git_checkpoint",
                "Save a checkpoint of the whole project (git commit if a git binary exists, "
                        + "otherwise a zip snapshot in .makru/checkpoints). Call BEFORE making edits.",
                schema("{\"message\":{\"type\":\"string\"}}", "\"message\"")));
        defs.add(new ToolDef("git_diff",
                "Show what changed since the last checkpoint (git diff/status, or changed-file list).",
                schema("{}", "")));
        defs.add(new ToolDef("git_undo",
                "Undo back to the checkpoint state. Destructive: un-checkpointed changes are lost. "
                        + "Refuses if no checkpoint exists.",
                schema("{}", "")));
        defs.add(new ToolDef("update_memory",
                "Append a dated note to the project memory (.makru/memory.md): decisions, structure, gotchas.",
                schema("{\"note\":{\"type\":\"string\"}}", "\"note\"")));
        defs.add(new ToolDef("read_memory",
                "Read the project memory (.makru/memory.md) written by earlier agent sessions.",
                schema("{}", "")));
        return defs;
    }

    private static String schema(String propertiesJson, String requiredCsv) {
        return "{\"type\":\"object\",\"properties\":" + propertiesJson
                + ",\"required\":[" + requiredCsv + "]}";
    }

    // -------------------------------------------------------------- dispatch

    /** Executes one tool call. Returns text for the model; never returns null. */
    public String execute(String name, String argumentsJson) throws Exception {
        JSONObject args = (argumentsJson == null || argumentsJson.trim().isEmpty())
                ? new JSONObject() : new JSONObject(argumentsJson);
        switch (name == null ? "" : name) {
            case "list_files": return listFiles(args.optString("path", "."));
            case "read_file": {
                String path = requiredString(args, "path");
                return path == null
                        ? "ERROR: read_file requires a non-empty 'path' argument"
                        : readFile(path);
            }
            case "write_file": {
                String path = requiredString(args, "path");
                if (path == null) {
                    return "ERROR: write_file requires a non-empty 'path' argument";
                }
                // Missing/null content must never truncate the file to empty.
                if (!args.has("content") || args.isNull("content")) {
                    return "ERROR: write_file requires a 'content' argument; "
                            + "refusing to write (file left untouched)";
                }
                return writeFile(path, args.optString("content", ""));
            }
            case "search_files": {
                String query = requiredString(args, "query");
                return query == null
                        ? "ERROR: search_files requires a non-empty 'query' argument"
                        : searchFiles(query);
            }
            case "run_build": return runBuild();
            case "git_checkpoint": return gitCheckpoint(args.optString("message", "makru checkpoint"));
            case "git_diff": return gitDiff();
            case "git_undo": return gitUndo();
            case "update_memory": {
                String note = requiredString(args, "note");
                return note == null
                        ? "ERROR: update_memory requires a non-empty 'note' argument"
                        : updateMemory(note);
            }
            case "read_memory": return readMemory();
            default: return "ERROR: unknown tool '" + name + "'";
        }
    }

    private static String requiredString(JSONObject args, String key) {
        if (!args.has(key) || args.isNull(key)) return null;
        String value = args.optString(key, "");
        return value.trim().isEmpty() ? null : value;
    }

    // ---------------------------------------------------------------- paths

    /** Canonicalizes {@code path} inside the project; rejects escapes. */
    private File resolve(String path) throws IOException {
        String p = path == null ? "" : path.trim();
        File f = p.isEmpty() || p.equals(".") ? projectRoot : new File(projectRoot, p);
        File canonical = f.getCanonicalFile();
        String root = projectRoot.getPath();
        if (!canonical.getPath().equals(root)
                && !canonical.getPath().startsWith(root + File.separator)) {
            throw new SecurityException("path escapes project root: " + path);
        }
        return canonical;
    }

    private String relative(File f) {
        String root = projectRoot.getPath();
        String p = f.getPath();
        return p.equals(root) ? "." : p.substring(root.length() + 1).replace(File.separatorChar, '/');
    }

    private static boolean isSkippedDir(File dir) {
        return SKIP_DIRS.contains(dir.getName());
    }

    private void collectFiles(File dir, List<File> out, int cap) {
        collectFiles(dir, out, cap, new HashSet<String>());
    }

    /**
     * Recursive walk with containment: every child is canonicalized and
     * skipped when it escapes the project root (symlink out), and visited
     * canonical directories are remembered so symlink cycles terminate.
     */
    private void collectFiles(File dir, List<File> out, int cap, Set<String> visited) {
        if (out.size() >= cap || dir == null || !dir.exists()) return;
        File canonicalDir;
        try {
            canonicalDir = dir.getCanonicalFile();
        } catch (IOException e) {
            return;
        }
        if (!isInsideRoot(canonicalDir)) return;
        if (canonicalDir.isFile()) {
            out.add(canonicalDir);
            return;
        }
        if (!visited.add(canonicalDir.getPath())) return;
        File[] children = canonicalDir.listFiles();
        if (children == null) return;
        Arrays.sort(children, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        for (File child : children) {
            if (out.size() >= cap) return;
            File canonical;
            try {
                canonical = child.getCanonicalFile();
            } catch (IOException e) {
                continue;
            }
            if (!isInsideRoot(canonical)) continue;
            if (canonical.isDirectory()) {
                if (!isSkippedDir(canonical)) collectFiles(canonical, out, cap, visited);
            } else if (canonical.isFile()) {
                out.add(canonical);
            }
        }
    }

    private boolean isInsideRoot(File canonical) {
        String root = projectRoot.getPath();
        return canonical.getPath().equals(root)
                || canonical.getPath().startsWith(root + File.separator);
    }

    private static boolean looksBinary(byte[] bytes, int length) {
        int n = Math.min(length, 8192);
        for (int i = 0; i < n; i++) {
            if (bytes[i] == 0) return true;
        }
        return false;
    }

    // ------------------------------------------------------------ file tools

    private String listFiles(String path) throws IOException {
        File target = resolve(path);
        if (!target.exists()) return "ERROR: not found: " + path;
        if (target.isFile()) return relative(target) + " (" + target.length() + " bytes)";
        List<File> files = new ArrayList<>();
        collectFiles(target, files, LIST_CAP + 1);
        StringBuilder sb = new StringBuilder();
        sb.append("Files under ").append(relative(target)).append(":\n");
        int shown = 0;
        for (File f : files) {
            if (shown >= LIST_CAP) {
                sb.append("... truncated at ").append(LIST_CAP).append(" files\n");
                break;
            }
            sb.append(relative(f)).append(" (").append(f.length()).append(" bytes)\n");
            shown++;
        }
        if (shown == 0) sb.append("(empty)\n");
        return sb.toString();
    }

    private String readFile(String path) throws IOException {
        File target = resolve(path);
        if (!target.isFile()) return "ERROR: not a file: " + path;
        long total = target.length();
        // Stream only cap+1 bytes; never load a huge file whole.
        byte[] head = new byte[READ_CAP_BYTES + 1];
        int read = 0;
        try (InputStream in = new FileInputStream(target)) {
            int n;
            while (read < head.length
                    && (n = in.read(head, read, head.length - read)) > 0) {
                read += n;
            }
        }
        if (looksBinary(head, read)) {
            return "ERROR: binary file, not shown: " + relative(target)
                    + " (" + total + " bytes)";
        }
        if (total <= READ_CAP_BYTES) {
            return new String(head, 0, read, StandardCharsets.UTF_8);
        }
        return new String(head, 0, READ_CAP_BYTES, StandardCharsets.UTF_8)
                + "\n... [truncated: showing first " + READ_CAP_BYTES
                + " of " + total + " bytes of " + relative(target) + "]";
    }

    private String writeFile(String path, String content) throws IOException {
        File target = resolve(path);
        String rel = relative(target);
        if (rel.equals(".") || rel.startsWith(".git/") || rel.startsWith(".makru/")) {
            return "ERROR: refusing to write to " + rel
                    + " (.git/.makru are managed by checkpoint/memory tools)";
        }
        byte[] bytes = (content == null ? "" : content).getBytes(StandardCharsets.UTF_8);
        if (bytes.length > WRITE_CAP_BYTES) {
            return "ERROR: content is " + bytes.length + " bytes, cap is "
                    + WRITE_CAP_BYTES + "; split the file or write less";
        }
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            return "ERROR: cannot create folder " + relative(parent);
        }
        Files.write(target.toPath(), bytes);
        return "Wrote " + rel + " (" + bytes.length + " bytes)";
    }

    private String searchFiles(String query) throws IOException {
        if (query == null || query.trim().isEmpty()) return "ERROR: empty query";
        String needle = query.toLowerCase(Locale.ROOT);
        List<File> files = new ArrayList<>();
        collectFiles(projectRoot, files, 10000);
        StringBuilder sb = new StringBuilder();
        int matches = 0;
        for (File f : files) {
            if (matches >= SEARCH_MATCH_CAP) break;
            if (f.length() > WRITE_CAP_BYTES) continue;
            byte[] bytes = Files.readAllBytes(f.toPath());
            if (looksBinary(bytes, bytes.length)) continue;
            String[] lines = new String(bytes, StandardCharsets.UTF_8).split("\n", -1);
            for (int i = 0; i < lines.length && matches < SEARCH_MATCH_CAP; i++) {
                if (lines[i].toLowerCase(Locale.ROOT).contains(needle)) {
                    String line = lines[i].trim();
                    if (line.length() > 200) line = line.substring(0, 200) + "...";
                    sb.append(relative(f)).append(':').append(i + 1)
                            .append(": ").append(line).append('\n');
                    matches++;
                }
            }
        }
        if (matches == 0) return "No matches for: " + query;
        if (matches >= SEARCH_MATCH_CAP) {
            sb.append("... truncated at ").append(SEARCH_MATCH_CAP).append(" matches\n");
        }
        return sb.toString();
    }

    // ----------------------------------------------------------------- build

    /**
     * Runs {@code ./gradlew assembleDebug} in the project dir.
     * Shell: appFiles/usr/bin/bash, else usr/bin/sh, else /system/bin/sh.
     * See class javadoc: proven env layout, unproven on-device build path.
     */
    private String runBuild() throws Exception {
        File gradlew = new File(projectRoot, "gradlew");
        if (!gradlew.isFile()) {
            return "exit_code: -1\nERROR: no gradlew in project root " + projectRoot
                    + " - this does not look like a Gradle project root";
        }
        // Wrapper scripts copied from templates/assets may lose the exec bit.
        //noinspection ResultOfMethodCallIgnored
        gradlew.setExecutable(true);

        if (appFilesDir != null) {
            File javaHome = new File(appFilesDir, "usr/lib/jvm/java-21-openjdk");
            File androidHome = new File(appFilesDir, "home/android-sdk");
            if (!javaHome.isDirectory() || !androidHome.isDirectory()) {
                return "exit_code: -1\nERROR: IDE setup incomplete: "
                        + (!javaHome.isDirectory()
                                ? "JAVA_HOME dir missing (" + javaHome + ") " : "")
                        + (!androidHome.isDirectory()
                                ? "ANDROID_HOME dir missing (" + androidHome + ")" : "")
                        + " - finish the Makru first-run setup (JDK/Android SDK"
                        + " download) before run_build can work.";
            }
        }

        String shell = pickShell();
        // Invoke the wrapper through the shell explicitly: gradlew is a
        // shell script and may not be directly exec-able on Android.
        ProcessBuilder pb = new ProcessBuilder(
                shell, "./gradlew", "assembleDebug", "--console=plain");
        pb.directory(projectRoot);
        applyAppEnv(pb.environment());
        ProcessResult result = runProcess(pb, BUILD_TIMEOUT_MINUTES, TimeUnit.MINUTES);
        String tail = tail(result.output, BUILD_OUTPUT_TAIL_CHARS);
        if (result.timedOut) {
            String stopNote = "";
            try {
                ProcessBuilder stop = new ProcessBuilder(shell, "./gradlew", "--stop");
                stop.directory(projectRoot);
                applyAppEnv(stop.environment());
                runProcess(stop, 1, TimeUnit.MINUTES);
                stopNote = " (gradlew --stop attempted)";
            } catch (Exception ignored) {
                stopNote = " (gradlew --stop attempt failed)";
            }
            return "exit_code: -2\nERROR: build timed out after "
                    + BUILD_TIMEOUT_MINUTES + " minutes and was killed"
                    + stopNote + "\n" + tail;
        }
        return "exit_code: " + result.exitCode + "\n" + tail;
    }

    private String pickShell() {
        if (appFilesDir != null) {
            File bash = new File(appFilesDir, "usr/bin/bash");
            if (bash.canExecute()) return bash.getPath();
            File sh = new File(appFilesDir, "usr/bin/sh");
            if (sh.canExecute()) return sh.getPath();
        }
        return "/system/bin/sh";
    }

    /** Mirrors Environment.putEnvironment() names, derived from appFilesDir. */
    private void applyAppEnv(Map<String, String> env) {
        if (appFilesDir == null) return;
        File prefix = new File(appFilesDir, "usr");
        File home = new File(appFilesDir, "home");
        env.put("HOME", home.getPath());
        env.put("PREFIX", prefix.getPath());
        env.put("SYSROOT", prefix.getPath());
        env.put("PATH", new File(prefix, "bin").getPath() + ":/system/bin:/system/xbin");
        env.put("TMPDIR", new File(prefix, "tmp").getPath());
        env.put("LANG", "en_US.UTF-8");
        File javaHome = new File(prefix, "lib/jvm/java-21-openjdk");
        if (javaHome.isDirectory()) env.put("JAVA_HOME", javaHome.getPath());
        File androidHome = new File(home, "android-sdk");
        if (androidHome.isDirectory()) {
            env.put("ANDROID_HOME", androidHome.getPath());
            env.put("ANDROID_SDK_ROOT", androidHome.getPath());
        }
        env.put("ANDROID_USER_HOME", new File(home, ".android").getPath());
        env.put("GRADLE_USER_HOME", new File(home, ".gradle").getPath());
    }

    // ------------------------------------------------------- checkpoint: git

    /** Native git if present (usr/bin/git, else PATH); null on a stock phone, most likely. */
    private File findGit() {
        if (appFilesDir != null) {
            File git = new File(appFilesDir, "usr/bin/git");
            if (git.canExecute()) return git;
        }
        String path = System.getenv("PATH");
        if (path != null) {
            for (String dir : path.split(File.pathSeparator)) {
                File git = new File(dir, "git");
                if (git.canExecute()) return git;
            }
        }
        return null;
    }

    private boolean hasGitRepo() {
        return new File(projectRoot, ".git").exists();
    }

    private String gitCheckpoint(String message) throws Exception {
        File git = findGit();
        if (git != null) {
            try {
                return gitCheckpointNative(git, message);
            } catch (Exception e) {
                // Best-effort git: fall through to the snapshot, and say so.
                return "Native git checkpoint failed (" + e.getMessage()
                        + "), used snapshot instead.\n" + snapshotCheckpoint(message);
            }
        }
        return snapshotCheckpoint(message);
    }

    private String gitCheckpointNative(File git, String message) throws Exception {
        StringBuilder log = new StringBuilder();
        if (!hasGitRepo()) {
            log.append(runGit(git, "init")).append('\n');
            runGit(git, "config", "user.email", "makru@byteloomlabs.local");
            runGit(git, "config", "user.name", "Makru Agent");
        }
        runGit(git, "add", "-A");
        log.append(runGit(git, "commit", "--allow-empty", "-m",
                message == null || message.trim().isEmpty() ? "makru checkpoint" : message));
        String hash = runGit(git, "rev-parse", "HEAD").trim();
        writeCheckpointRecord("git", hash, message);
        return "Git checkpoint created (" + hash + ").\n" + log;
    }

    private String gitDiff() throws Exception {
        File git = findGit();
        JSONObject record = readCheckpointRecord();
        if (git != null && hasGitRepo() && record != null
                && "git".equals(record.optString("kind"))) {
            String hash = record.optString("id", "");
            String status = runGit(git, "status", "--porcelain");
            String diff = runGit(git, "diff", hash);
            if (status.trim().isEmpty() && diff.trim().isEmpty()) {
                return "No changes since recorded git checkpoint " + hash + ".";
            }
            return "Changed files:\n" + status + "\nDiff:\n" + tail(diff, BUILD_OUTPUT_TAIL_CHARS);
        }
        return snapshotDiff();
    }

    private String gitUndo() throws Exception {
        File git = findGit();
        JSONObject record = readCheckpointRecord();
        if (git != null && hasGitRepo() && record != null
                && "git".equals(record.optString("kind"))) {
            String hash = record.optString("id", "");
            if (hash.isEmpty()) {
                return "ERROR: checkpoint record has no git hash; refusing to undo.";
            }
            String head = runGit(git, "rev-parse", "HEAD").trim();
            if (!head.equals(hash)) {
                return "ERROR: HEAD (" + head + ") no longer matches the recorded"
                        + " checkpoint (" + hash + ") - commits happened since."
                        + " Refusing to undo; nothing was touched.";
            }
            String out = runGit(git, "reset", "--hard", hash);
            return "Undone to recorded git checkpoint " + hash
                    + " (reset --hard). Uncommitted changes were discarded.\n" + out;
        }
        if (record != null && "snapshot".equals(record.optString("kind"))) {
            return snapshotUndo();
        }
        return "ERROR: no recorded checkpoint (.makru/checkpoint.json) exists;"
                + " refusing to undo. Call git_checkpoint first. Nothing was touched.";
    }

    // ------------------------------------------------ checkpoint record

    private File checkpointRecordFile() {
        return new File(projectRoot, ".makru/checkpoint.json");
    }

    /** Records {kind, id/hash, created, message} atomically (temp+rename). */
    private void writeCheckpointRecord(String kind, String id, String message)
            throws Exception {
        JSONObject record = new JSONObject();
        record.put("kind", kind);
        record.put("id", id);
        record.put("hash", id);
        record.put("created", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                .format(new Date()));
        record.put("message", message == null ? "" : message);
        writeAtomic(checkpointRecordFile(),
                record.toString().getBytes(StandardCharsets.UTF_8));
    }

    private JSONObject readCheckpointRecord() {
        File f = checkpointRecordFile();
        if (!f.isFile()) return null;
        try {
            return new JSONObject(new String(Files.readAllBytes(f.toPath()),
                    StandardCharsets.UTF_8));
        } catch (Exception e) {
            return null;
        }
    }

    private static void writeAtomic(File target, byte[] bytes) throws IOException {
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("cannot create folder " + parent);
        }
        File tmp = new File(parent, target.getName() + ".tmp");
        Files.write(tmp.toPath(), bytes);
        if (!tmp.renameTo(target)) {
            Files.move(tmp.toPath(), target.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private ProcessBuilder gitCommand(File git, String... args) {
        List<String> cmd = new ArrayList<>();
        cmd.add(git.getPath());
        cmd.addAll(Arrays.asList(args));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(projectRoot);
        applyAppEnv(pb.environment());
        return pb;
    }

    private String runGit(File git, String... args) throws Exception {
        ProcessResult r = runProcess(gitCommand(git, args), 5, TimeUnit.MINUTES);
        if (r.timedOut) throw new IOException("git " + args[0] + " timed out");
        if (r.exitCode != 0) {
            throw new IOException("git " + args[0] + " exit " + r.exitCode + ": "
                    + tail(r.output, 1000));
        }
        return r.output.trim();
    }

    // --------------------------------------------------- checkpoint: snapshot

    private File checkpointsDir() {
        return new File(projectRoot, ".makru/checkpoints");
    }

    /** Latest snapshot zip, or null. Names are timestamps, so lexical max is newest. */
    private File latestSnapshot() {
        File[] zips = checkpointsDir().listFiles((d, name) -> name.endsWith(".zip"));
        if (zips == null || zips.length == 0) return null;
        Arrays.sort(zips, (a, b) -> a.getName().compareTo(b.getName()));
        return zips[zips.length - 1];
    }

    /** Snapshot zip named by the checkpoint record, else latest (legacy). */
    private File recordedSnapshot() {
        JSONObject record = readCheckpointRecord();
        if (record != null && "snapshot".equals(record.optString("kind"))) {
            File zip = new File(checkpointsDir(), record.optString("id", ""));
            if (zip.isFile()) return zip;
        }
        return null;
    }

    private Map<String, String> currentHashes(List<File> filesOut) throws Exception {
        List<File> files = new ArrayList<>();
        collectFiles(projectRoot, files, 100000);
        Map<String, String> hashes = new TreeMap<>();
        for (File f : files) {
            if (f.length() > SNAPSHOT_FILE_CAP_BYTES) continue;
            hashes.put(relative(f), sha256(f));
            if (filesOut != null) filesOut.add(f);
        }
        return hashes;
    }

    private String snapshotCheckpoint(String message) throws Exception {
        File dir = checkpointsDir();
        if (!dir.exists() && !dir.mkdirs()) {
            return "ERROR: cannot create " + dir;
        }
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(new Date());
        File zip = new File(dir, stamp + ".zip");
        File tmpZip = new File(dir, stamp + ".zip.tmp");
        List<File> files = new ArrayList<>();
        Map<String, String> hashes = currentHashes(files);

        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(tmpZip))) {
            byte[] buffer = new byte[64 * 1024];
            for (File f : files) {
                zos.putNextEntry(new ZipEntry(relative(f)));
                try (InputStream in = new FileInputStream(f)) {
                    int n;
                    while ((n = in.read(buffer)) > 0) zos.write(buffer, 0, n);
                }
                zos.closeEntry();
            }
        }
        // Verify before it becomes the checkpoint: entry count must match.
        try (ZipFile check = new ZipFile(tmpZip)) {
            if (check.size() != files.size()) {
                //noinspection ResultOfMethodCallIgnored
                tmpZip.delete();
                return "ERROR: snapshot verification failed (expected " + files.size()
                        + " entries, zip has " + check.size() + "); checkpoint NOT saved";
            }
        }
        if (!tmpZip.renameTo(zip)) {
            Files.move(tmpZip.toPath(), zip.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        JSONObject manifest = new JSONObject();
        manifest.put("message", message == null ? "" : message);
        manifest.put("created", stamp);
        manifest.put("hashes", new JSONObject(hashes));
        writeAtomic(new File(dir, stamp + ".json"),
                manifest.toString().getBytes(StandardCharsets.UTF_8));
        writeCheckpointRecord("snapshot", zip.getName(), message);
        pruneSnapshots(5);
        return "Snapshot checkpoint created: .makru/checkpoints/" + zip.getName()
                + " (" + files.size() + " files, " + zip.length() + " bytes). "
                + "Note: no native git binary found, so checkpoints are zip snapshots "
                + "(build/.git/.gradle excluded; files over 20MB excluded).";
    }

    /** Keeps the newest {@code keep} snapshot zip+json pairs. */
    private void pruneSnapshots(int keep) {
        File[] zips = checkpointsDir().listFiles((d, name) -> name.endsWith(".zip"));
        if (zips == null || zips.length <= keep) return;
        Arrays.sort(zips, (a, b) -> a.getName().compareTo(b.getName()));
        for (int i = 0; i < zips.length - keep; i++) {
            //noinspection ResultOfMethodCallIgnored
            zips[i].delete();
            //noinspection ResultOfMethodCallIgnored
            new File(checkpointsDir(),
                    zips[i].getName().replace(".zip", ".json")).delete();
        }
    }

    private Map<String, String> latestManifestHashes() throws Exception {
        File zip = recordedSnapshot();
        if (zip == null) return null;
        File manifestFile = new File(checkpointsDir(),
                zip.getName().replace(".zip", ".json"));
        if (!manifestFile.isFile()) return null;
        JSONObject hashes = new JSONObject(new String(
                Files.readAllBytes(manifestFile.toPath()), StandardCharsets.UTF_8))
                .optJSONObject("hashes");
        if (hashes == null) return null;
        Map<String, String> map = new TreeMap<>();
        java.util.Iterator<String> keys = hashes.keys();
        while (keys.hasNext()) {
            String k = keys.next();
            map.put(k, hashes.optString(k, ""));
        }
        return map;
    }

    private String snapshotDiff() throws Exception {
        Map<String, String> before = latestManifestHashes();
        if (before == null) {
            return "No recorded snapshot checkpoint (.makru/checkpoint.json), so there is "
                    + "nothing to diff against. Call git_checkpoint first.";
        }
        Map<String, String> now = currentHashes(null);
        StringBuilder sb = new StringBuilder("Changes since last snapshot checkpoint:\n");
        int changes = 0;
        for (Map.Entry<String, String> e : now.entrySet()) {
            String old = before.get(e.getKey());
            if (old == null) {
                sb.append("added: ").append(e.getKey()).append('\n');
                changes++;
            } else if (!old.equals(e.getValue())) {
                sb.append("modified: ").append(e.getKey()).append('\n');
                changes++;
            }
        }
        for (String path : before.keySet()) {
            if (!now.containsKey(path)) {
                sb.append("deleted: ").append(path).append('\n');
                changes++;
            }
        }
        return changes == 0 ? "No changes since last snapshot checkpoint." : sb.toString();
    }

    /**
     * Restores the LATEST snapshot (state at checkpoint time). This differs from the
     * recorded-hash git reset: snapshot undo discards everything changed since the
     * checkpoint, it does not step one checkpoint further back.
     */
    private String snapshotUndo() throws Exception {
        File zip = recordedSnapshot();
        if (zip == null) {
            return "ERROR: no recorded snapshot checkpoint exists; refusing to undo."
                    + " Nothing was touched.";
        }
        // Verify the zip is readable BEFORE deleting anything.
        try (ZipFile check = new ZipFile(zip)) {
            java.util.Enumeration<? extends ZipEntry> entries = check.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (!entry.isDirectory()) {
                    resolve(entry.getName()); // zip-slip guard, pre-checked
                }
            }
        } catch (Exception e) {
            return "ERROR: checkpoint zip " + zip.getName() + " is not readable ("
                    + e.getMessage() + "); refusing to undo. Nothing was touched.";
        }
        // Delete current in-scope files first so files added since the
        // checkpoint go away. Files over the snapshot cap were never in
        // the snapshot, so they are preserved, not deleted.
        List<File> current = new ArrayList<>();
        collectFiles(projectRoot, current, 100000);
        int deleted = 0;
        int preservedLarge = 0;
        for (File f : current) {
            if (f.length() > SNAPSHOT_FILE_CAP_BYTES) {
                preservedLarge++;
                continue;
            }
            if (f.delete()) deleted++;
        }
        int restored = 0;
        try (ZipInputStream zis = new ZipInputStream(new FileInputStream(zip))) {
            ZipEntry entry;
            byte[] buffer = new byte[64 * 1024];
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                File target = resolve(entry.getName()); // zip-slip guard
                File parent = target.getParentFile();
                if (parent != null && !parent.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    parent.mkdirs();
                }
                try (FileOutputStream out = new FileOutputStream(target)) {
                    int n;
                    while ((n = zis.read(buffer)) > 0) out.write(buffer, 0, n);
                }
                restored++;
            }
        }
        return "Restored recorded snapshot checkpoint " + zip.getName() + ": " + restored
                + " files restored, " + deleted + " current files removed first"
                + (preservedLarge > 0
                        ? ", " + preservedLarge + " large (>20MB) files preserved" : "")
                + ". Changes made after that checkpoint are gone.";
    }

    private static String sha256(File f) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(f)) {
            byte[] buffer = new byte[64 * 1024];
            int n;
            while ((n = in.read(buffer)) > 0) digest.update(buffer, 0, n);
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : digest.digest()) sb.append(String.format(Locale.US, "%02x", b));
        return sb.toString();
    }

    // ---------------------------------------------------------------- memory

    private File memoryFile() {
        return new File(projectRoot, ".makru/memory.md");
    }

    private String readMemory() throws IOException {
        File f = memoryFile();
        if (!f.isFile()) return "(no project memory yet)";
        long total = f.length();
        if (total <= READ_CAP_BYTES) {
            return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
        }
        // Newest notes matter most: return the TAIL, not the head.
        byte[] tailBytes = new byte[READ_CAP_BYTES];
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            raf.seek(total - READ_CAP_BYTES);
            raf.readFully(tailBytes);
        }
        return "... [memory truncated: showing last " + READ_CAP_BYTES
                + " of " + total + " bytes]\n"
                + new String(tailBytes, StandardCharsets.UTF_8);
    }

    private String updateMemory(String note) throws IOException {
        if (note == null || note.trim().isEmpty()) return "ERROR: empty note";
        String trimmed = note.trim();
        if (trimmed.length() > 4000) {
            trimmed = trimmed.substring(0, 4000) + "... [note truncated at 4000 chars]";
        }
        File f = memoryFile();
        File parent = f.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            return "ERROR: cannot create " + parent;
        }
        String stamp = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date());
        StringBuilder sb = new StringBuilder();
        if (!f.exists()) sb.append("# Makru project memory\n");
        sb.append("\n- [").append(stamp).append("] ").append(trimmed).append('\n');
        try (FileOutputStream out = new FileOutputStream(f, true)) {
            out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        }
        return "Memory updated (.makru/memory.md).";
    }

    // --------------------------------------------------------------- process

    private static final class ProcessResult {
        final int exitCode;
        final String output;
        final boolean timedOut;

        ProcessResult(int exitCode, String output, boolean timedOut) {
            this.exitCode = exitCode;
            this.output = output;
            this.timedOut = timedOut;
        }
    }

    /**
     * Runs a process, merging stderr into stdout, keeping only a tail of the output
     * in memory (build logs can be megabytes; the model only ever sees the tail).
     */
    private ProcessResult runProcess(ProcessBuilder pb, long timeout, TimeUnit unit)
            throws Exception {
        pb.redirectErrorStream(true);
        pb.redirectInput(new File("/dev/null"));
        Process process = pb.start();
        currentProcess = process;
        StringBuilder tailBuffer = new StringBuilder();
        Thread reader = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(
                    process.getInputStream(), StandardCharsets.UTF_8))) {
                char[] chunk = new char[4096];
                int n;
                while ((n = br.read(chunk)) > 0) {
                    synchronized (tailBuffer) {
                        tailBuffer.append(chunk, 0, n);
                        if (tailBuffer.length() > 65536) {
                            tailBuffer.delete(0, tailBuffer.length() - 65536);
                        }
                    }
                }
            } catch (IOException ignored) {
                // Process killed / stream closed: whatever was captured stands.
            }
        });
        reader.setDaemon(true);
        reader.start();
        boolean finished;
        try {
            finished = process.waitFor(timeout, unit);
        } finally {
            if (currentProcess == process && !process.isAlive()) {
                currentProcess = null;
            }
        }
        if (!finished) {
            process.destroyForcibly();
            process.waitFor(10, TimeUnit.SECONDS);
        }
        if (currentProcess == process) {
            currentProcess = null;
        }
        reader.join(5000);
        String output;
        synchronized (tailBuffer) {
            output = tailBuffer.toString();
        }
        return new ProcessResult(finished ? process.exitValue() : -2, output, !finished);
    }

    private static String tail(String text, int maxChars) {
        if (text == null) return "";
        return text.length() <= maxChars ? text : text.substring(text.length() - maxChars);
    }

    // Kept for callers that want the file list without parsing tool text.
    List<String> listRelativePaths() {
        List<File> files = new ArrayList<>();
        collectFiles(projectRoot, files, LIST_CAP);
        List<String> paths = new ArrayList<>();
        for (File f : files) paths.add(relative(f));
        Collections.sort(paths);
        return paths;
    }

}
