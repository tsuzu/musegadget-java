package musegadget.executor;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

import musegadget.MuseGadgetException;
import musegadget.linkclient.DeviceDescription;
import musegadget.linkclient.LinkClient;
import musegadget.wirejson.JNum;
import musegadget.wirejson.Obj;
import musegadget.wirejson.WireJson;

/**
 * Runs the device's commands as one account; port of
 * musegadget.executor / Go executor/executor.go: the built-in commands
 * (device.health, system.run, file.read, file.write) plus drop-in
 * commands from a commands.d directory (see {@link Commands}).
 *
 * <p>DIFFERENCES from Go: child processes are started with
 * {@link ProcessBuilder} and keep the JVM's uid/gid — pure Java cannot
 * setuid a child the way the Go port does with SysProcAttr.Credential
 * (see {@link Account}). Environment, working directory, timeouts and
 * output caps match the Go port. A signal-killed child's exit code is
 * the JVM's {@code Process.exitValue()} (128+signal on Linux) where Go
 * reports the negative signal number.
 */
public final class Executor {
    /** Software version sent in registration and device.health (Go: musegadget.Version). */
    public static final String VERSION = "0.1.0";

    public static final int DEFAULT_TIMEOUT_S = 120;
    public static final int MAX_TIMEOUT_S = 600;
    public static final Duration KILL_GRACE = Duration.ofSeconds(2);
    /** Output bound per stream; the budget is for the wire message. */
    public static final int MAX_OUTPUT_BYTES = 96 * 1024;
    public static final String SAFE_PATH = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin";
    /** The VM's per-message ceiling for link.register (Go: linkclient.MaxControlMessageBytes). */
    static final int MAX_CONTROL_MESSAGE_BYTES = LinkClient.MAX_CONTROL_MESSAGE_BYTES;

    public final Account account;
    private final Map<String, DropInCommand> dropIns = new LinkedHashMap<>();
    private Map<String, DropInCommand> admitted;

    /**
     * Creates an executor; drop-ins whose name collides with a built-in
     * are ignored, as in the reference.
     */
    public Executor(Account account, List<DropInCommand> dropIns) {
        this.account = account;
        if (dropIns != null) {
            for (DropInCommand cmd : dropIns) {
                if (BUILTIN_SPECS.containsKey(cmd.name)) {
                    continue;
                }
                this.dropIns.put(cmd.name, cmd);
            }
        }
        this.admitted = this.dropIns;
    }

    public Account account() {
        return account;
    }

    // ------------------------------------------------------------ specs

    private static final Map<String, CommandSpec> BUILTIN_SPECS = builtinSpecMap();

    private static Map<String, CommandSpec> builtinSpecMap() {
        Map<String, CommandSpec> specs = new LinkedHashMap<>();
        specs.put("system.run", new CommandSpec(
                "Run a shell command on this Linux device with bash and return its "
                        + "stdout, stderr and exit code. Output over 96 KiB per stream is truncated.",
                List.of(new Param("command", new ParamSpec("string", "Shell command line to run."))),
                List.of(
                        new Param("cwd", new ParamSpec("string", "Working directory. Default: the account's home.")),
                        new Param("timeout_ms", new ParamSpec("integer",
                                "Kill the command after this long. Default 120000, max 600000."))),
                MAX_TIMEOUT_S * 1000 + 5000));
        specs.put("file.read", new CommandSpec(
                "Read up to 64 KiB of a file, base64-encoded. Call again with next_offset until eof.",
                List.of(new Param("path", new ParamSpec("string", "Absolute path."))),
                List.of(
                        new Param("offset", new ParamSpec("integer", "Byte offset. Default 0.")),
                        new Param("limit", new ParamSpec("integer", "Max bytes, up to 65536."))),
                null));
        specs.put("file.write", new CommandSpec(
                "Write a file in chunks of up to 64 KiB (base64). Start at offset 0, "
                        + "send chunks in order, and set final=true on the last one; the file "
                        + "is replaced atomically, and only if sha256 (when given) matches.",
                List.of(
                        new Param("path", new ParamSpec("string", "Absolute destination path.")),
                        new Param("data_b64", new ParamSpec("string", "This chunk's bytes, base64-encoded."))),
                List.of(
                        new Param("offset", new ParamSpec("integer", "Byte offset of this chunk. Default 0.")),
                        new Param("final", new ParamSpec("boolean", "True on the last chunk. Default false.")),
                        new Param("sha256", new ParamSpec("string",
                                "Hex SHA-256 of the whole file, checked on the final chunk.")),
                        new Param("create_parents", new ParamSpec("boolean",
                                "Create missing parent directories. Default false.")),
                        new Param("overwrite", new ParamSpec("boolean", "Replace an existing file. Default true."))),
                null));
        specs.put("device.health", new CommandSpec(
                "Device status: uptime, load, memory, disk, temperature, software version.",
                List.of(), List.of(), null));
        return specs;
    }

    /** Returns the built-in command specs (name -> spec object). */
    public static Map<String, Object> builtinSpecs() {
        Map<String, Object> specs = new LinkedHashMap<>();
        for (Map.Entry<String, CommandSpec> e : BUILTIN_SPECS.entrySet()) {
            specs.put(e.getKey(), e.getValue().toObj());
        }
        return specs;
    }

    /**
     * Returns the commands_v2 map, admitting drop-in definitions in name
     * order while the actual register message (with a dummy 36-char id)
     * stays within the control message budget. Built-ins are always
     * retained; refused definitions are not executable either.
     */
    public Map<String, Object> specs(String nodeId, String displayName, String version) {
        Map<String, Object> specs = builtinSpecs();
        java.util.function.BooleanSupplier fits = () -> {
            DeviceDescription device = new DeviceDescription(nodeId, displayName, version, specs);
            try {
                byte[] encoded = LinkClient.encodeMessage(
                        device.registerMessage("0".repeat(LinkClient.REGISTER_ID_BYTES)));
                return encoded.length <= MAX_CONTROL_MESSAGE_BYTES;
            } catch (RuntimeException e) {
                return false;
            }
        };
        if (!fits.getAsBoolean()) {
            throw new MuseGadgetException(
                    "device metadata and built-in commands exceed the registration budget");
        }
        List<String> names = new ArrayList<>(dropIns.keySet());
        names.sort(null);
        Map<String, DropInCommand> admittedNow = new HashMap<>();
        for (String name : names) {
            specs.put(name, dropIns.get(name).spec());
            if (fits.getAsBoolean()) {
                admittedNow.put(name, dropIns.get(name));
            } else {
                specs.remove(name);
                log("skipping command " + name + ": link.register would exceed "
                        + MAX_CONTROL_MESSAGE_BYTES + " bytes");
            }
        }
        this.admitted = admittedNow;
        return specs;
    }

    // ------------------------------------------------------------ dispatch

    static Map<String, Object> okResult(Object payload) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("payload", payload);
        return result;
    }

    static Map<String, Object> errorResult(String message) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", false);
        result.put("error", message);
        return result;
    }

    /** Dispatches one command and always returns a result dict. */
    public Map<String, Object> run(String command, Map<String, Object> params, Long timeoutMs) {
        if (params == null) {
            params = Map.of();
        }
        try {
            switch (command) {
                case "system.run":
                    return systemRun(params, timeoutMs);
                case "file.read":
                    return fileOpResult(FileOps.fileRead(params));
                case "file.write":
                    return fileOpResult(FileOps.fileWrite(params));
                case "device.health":
                    return okResult(Health.deviceHealth());
                default:
                    DropInCommand dropIn = admitted.get(command);
                    if (dropIn != null) {
                        return runDropIn(dropIn, params);
                    }
                    return errorResult("unsupported command: " + command);
            }
        } catch (RuntimeException e) {
            log(command + " failed: " + e.getMessage());
            return errorResult(String.valueOf(e.getMessage()));
        }
    }

    private static Map<String, Object> fileOpResult(FileOps.OpResult result) {
        if (result.error() != null) {
            return errorResult(result.error());
        }
        return okResult(result.payload());
    }

    // ------------------------------------------------------------ children

    private Map<String, String> childEnv() {
        String lang = System.getenv("LANG");
        if (lang == null) {
            lang = "C.UTF-8";
        }
        Map<String, String> env = new LinkedHashMap<>();
        env.put("HOME", account.home);
        env.put("USER", account.name);
        env.put("LOGNAME", account.name);
        env.put("PATH", SAFE_PATH);
        env.put("LANG", lang);
        return env;
    }

    /** One capped stream capture: stores at most cap+1 bytes, drains the rest. */
    private static final class CappedBuffer {
        private final ByteArrayOutputStream buf = new ByteArrayOutputStream();
        private final int cap;

        CappedBuffer(int cap) {
            this.cap = cap;
        }

        synchronized void write(byte[] chunk, int off, int len) {
            int room = cap + 1 - buf.size();
            if (room > 0) {
                buf.write(chunk, off, Math.min(room, len));
            }
        }

        synchronized byte[] bytes() {
            return buf.toByteArray();
        }
    }

    record ChildResult(byte[] stdout, byte[] stderr, int exitCode, boolean timedOut) {
    }

    /**
     * Runs argv in cwd with the given timeout and stdin. Returns stdout,
     * stderr (each capped at MAX_OUTPUT_BYTES+1), the exit code and
     * whether it timed out. A start failure is an IOException.
     *
     * <p>No setuid/setgid is performed: pure Java cannot switch a child's
     * credentials (the Go port does, when running as root).
     */
    ChildResult runChild(List<String> argv, String cwd, Duration timeout, byte[] stdin) throws IOException {
        ProcessBuilder builder = new ProcessBuilder(argv);
        if (cwd != null && !cwd.isEmpty()) {
            builder.directory(new File(cwd));
        }
        builder.environment().clear();
        builder.environment().putAll(childEnv());
        Process process = builder.start();

        Thread stdinThread = new Thread(() -> {
            try (OutputStream out = process.getOutputStream()) {
                if (stdin != null) {
                    out.write(stdin);
                    out.flush();
                }
            } catch (IOException ignored) {
            }
        });
        stdinThread.setDaemon(true);
        stdinThread.start();

        CappedBuffer stdout = new CappedBuffer(MAX_OUTPUT_BYTES);
        CappedBuffer stderr = new CappedBuffer(MAX_OUTPUT_BYTES);
        Thread outThread = drain(process.getInputStream(), stdout);
        Thread errThread = drain(process.getErrorStream(), stderr);

        long timeoutMs = Math.max(0, timeout.toMillis());
        boolean finished;
        try {
            finished = timeoutMs > 0 && process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            if (timeoutMs == 0) {
                finished = !process.isAlive();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            finished = false;
        }
        boolean timedOut = false;
        if (!finished) {
            timedOut = true;
            killTree(process);
            try {
                if (!process.waitFor(KILL_GRACE.toMillis(), TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly();
                    process.waitFor();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        int exitCode = process.exitValue();
        joinQuietly(outThread);
        joinQuietly(errThread);
        joinQuietly(stdinThread);
        return new ChildResult(stdout.bytes(), stderr.bytes(), exitCode, timedOut);
    }

    private static void killTree(Process process) {
        // Go kills the child's whole process group (Setpgid + kill(-pid));
        // the closest Java equivalent is destroying the process tree.
        try {
            process.descendants().forEach(handle -> {
                try {
                    handle.destroyForcibly();
                } catch (RuntimeException ignored) {
                }
            });
        } catch (RuntimeException ignored) {
        }
        process.destroyForcibly();
    }

    private static Thread drain(InputStream in, CappedBuffer buffer) {
        Thread thread = new Thread(() -> {
            byte[] chunk = new byte[8192];
            try {
                int n;
                while ((n = in.read(chunk)) >= 0) {
                    buffer.write(chunk, 0, n);
                }
            } catch (IOException ignored) {
            }
        });
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void joinQuietly(Thread thread) {
        try {
            thread.join(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ------------------------------------------------------------ system.run

    /** Implements the system.run command. */
    public Map<String, Object> systemRun(Map<String, Object> params, Long timeoutMs) {
        String command = WireJson.asString(params.get("command"));
        if (command == null || command.trim().isEmpty()) {
            return errorResult("command is required");
        }
        Long requested = null;
        if (params.containsKey("timeout_ms") && WireJson.truthy(params.get("timeout_ms"))) {
            Object raw = params.get("timeout_ms");
            requested = looseInt(raw);
            if (requested == null) {
                return errorResult("invalid timeout_ms: " + goValue(raw));
            }
        } else if (timeoutMs != null) {
            requested = timeoutMs;
        }
        double timeoutS = requested != null ? requested / 1000.0 : DEFAULT_TIMEOUT_S;
        if (timeoutS > MAX_TIMEOUT_S) {
            timeoutS = MAX_TIMEOUT_S;
        }
        String cwd = WireJson.asString(params.get("cwd"));
        if (cwd == null || cwd.isEmpty()) {
            cwd = account.home;
        }
        log("system.run as " + account.name + " (timeout " + formatG(timeoutS) + "s)");
        long started = System.currentTimeMillis();
        ChildResult child;
        try {
            child = runChild(List.of("/bin/bash", "-c", command), cwd,
                    Duration.ofMillis((long) (timeoutS * 1000)), null);
        } catch (IOException e) {
            return errorResult("could not start command: " + e.getMessage());
        }
        Clip out = clip(child.stdout());
        Clip errText = clip(child.stderr());
        Obj payload = new Obj()
                .set("stdout", out.text())
                .set("stderr", errText.text())
                .set("exit_code", (long) child.exitCode())
                .set("timed_out", child.timedOut())
                .set("truncated", out.cut() || errText.cut())
                .set("duration_ms", System.currentTimeMillis() - started);
        return okResult(payload);
    }

    // ------------------------------------------------------------ drop-ins

    /** Implements a drop-in command. */
    public Map<String, Object> runDropIn(DropInCommand command, Map<String, Object> params) {
        Obj checked;
        try {
            checked = command.checkParams(params);
        } catch (RuntimeException e) {
            return errorResult(e.getMessage());
        }
        byte[] request = WireJson.marshal(checked);
        double timeoutS = command.timeoutMs / 1000.0;
        log(command.name + " as " + account.name + " (timeout " + formatG(timeoutS) + "s)");
        ChildResult child;
        try {
            child = runChild(command.argv, account.home,
                    Duration.ofMillis((long) (timeoutS * 1000)), request);
        } catch (IOException e) {
            return errorResult("could not start " + command.argv.get(0) + ": " + e.getMessage());
        }
        if (child.timedOut()) {
            return errorResult(command.name + " timed out after " + formatG(timeoutS));
        }
        if (child.exitCode() != 0) {
            String text = toValidUTF8(new String(child.stderr(), StandardCharsets.UTF_8)).trim();
            String reason = "";
            if (!text.isEmpty()) {
                String[] lines = text.split("\n", -1);
                String last = lines[lines.length - 1].replaceAll("\r+$", "");
                reason = ": " + truncateRunes(last, 500);
            }
            return errorResult(command.name + " exited with " + child.exitCode() + reason);
        }
        Clip out = clip(child.stdout());
        if (!out.cut()) {
            try {
                Object value = WireJson.decode(out.text());
                Map<String, Object> payload = WireJson.asMap(value);
                if (payload != null) {
                    return okResult(payload);
                }
            } catch (RuntimeException ignored) {
                // Not JSON: fall through to the raw output payload.
            }
            return okResult(new Obj().set("output", out.text()));
        }
        return okResult(new Obj().set("output", out.text()).set("truncated", true));
    }

    // ------------------------------------------------------------ helpers

    /**
     * Converts a JSON value the way Python's int() would for the shapes
     * commands carry (numbers truncate, numeric strings parse). Returns
     * null when not convertible.
     */
    public static Long looseInt(Object v) {
        if (v instanceof JNum n) {
            if (n.isIntegral()) {
                try {
                    return n.longValue();
                } catch (RuntimeException e) {
                    return (long) n.doubleValue();
                }
            }
            try {
                return (long) n.doubleValue();
            } catch (RuntimeException e) {
                return null;
            }
        }
        if (v instanceof Boolean b) {
            return b ? 1L : 0L;
        }
        if (v instanceof String s) {
            String trimmed = s.trim();
            try {
                return Long.parseLong(trimmed);
            } catch (NumberFormatException ignored) {
            }
            try {
                return (long) Double.parseDouble(trimmed);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        if (v instanceof Byte || v instanceof Short || v instanceof Integer || v instanceof Long) {
            return ((Number) v).longValue();
        }
        if (v instanceof Float || v instanceof Double) {
            return (long) ((Number) v).doubleValue();
        }
        return null;
    }

    /** Rough Go %v formatting for the JSON shapes used in error strings. */
    public static String goValue(Object v) {
        if (v == null) {
            return "<nil>";
        }
        if (v instanceof String s) {
            return s;
        }
        if (v instanceof JNum n) {
            return n.raw();
        }
        if (v instanceof Boolean b) {
            return b ? "true" : "false";
        }
        try {
            return new String(WireJson.marshal(v), StandardCharsets.UTF_8);
        } catch (RuntimeException e) {
            return String.valueOf(v);
        }
    }

    public record Clip(String text, boolean cut) {
    }

    /**
     * Decodes data as UTF-8 (replacing bad bytes, as Java's decoder does)
     * and shrinks it until its Python-style JSON encoding fits the
     * output budget.
     */
    public static Clip clip(byte[] data) {
        boolean cut = data.length > MAX_OUTPUT_BYTES;
        int len = Math.min(data.length, MAX_OUTPUT_BYTES);
        String text = new String(data, 0, len, StandardCharsets.UTF_8);
        while (jsonEscapedLen(text) > MAX_OUTPUT_BYTES) {
            int[] codePoints = text.codePoints().toArray();
            int keep = codePoints.length * 3 / 4;
            text = new String(codePoints, 0, keep);
            cut = true;
        }
        return new Clip(text, cut);
    }

    /**
     * The length of Python's json.dumps(text) without the surrounding
     * quotes: non-ASCII costs 6 or 12 bytes per character.
     */
    public static int jsonEscapedLen(String text) {
        int length = 0;
        for (int i = 0; i < text.length();) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            switch (cp) {
                case '"', '\\', '\n', '\r', '\t', '\b', '\f' -> length += 2;
                default -> {
                    if (cp < 0x20 || cp > 0x7E) {
                        length += cp > 0xFFFF ? 12 : 6;
                    } else {
                        length += 1;
                    }
                }
            }
        }
        return length;
    }

    static String toValidUTF8(String s) {
        // Java Strings are already valid UTF-16 decoded from UTF-8 with
        // replacement, so this is the identity for our inputs.
        return s;
    }

    static String truncateRunes(String s, int n) {
        int[] codePoints = s.codePoints().toArray();
        if (codePoints.length <= n) {
            return s;
        }
        return new String(codePoints, 0, n);
    }

    /** Go's strconv.FormatFloat(v, 'g', -1, 64) for the ranges used here. */
    public static String formatG(double v) {
        if (v == Math.floor(v) && Math.abs(v) < 1e15) {
            return Long.toString((long) v);
        }
        String s = Double.toString(v);
        if (s.endsWith(".0")) {
            s = s.substring(0, s.length() - 2);
        }
        return s;
    }

    static void log(String message) {
        System.err.println("musegadget: " + message);
    }

    // Kept for parity with the Go port's sorted-map usage in specs
    // admission (drop-in names are processed in sorted order above).
    @SuppressWarnings("unused")
    private static final Class<?> SORTED_MAP = TreeMap.class;
}
