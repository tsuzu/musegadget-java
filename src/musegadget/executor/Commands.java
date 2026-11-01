package musegadget.executor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import musegadget.wirejson.JNum;
import musegadget.wirejson.WireJson;

/**
 * Drop-in command definitions from a commands.d directory; port of
 * musegadget.commands / Go executor/commands.go. One {@code <command>.json}
 * file defines one command:
 *
 * <pre>{"description": "...", "exec": ["/path/to/program", "arg"],
 *  "required": {"name": {"type": "string", "description": "..."}},
 *  "optional": {...}, "timeout_ms": 30000}</pre>
 *
 * The program gets one checked JSON object on stdin and answers with text
 * or a JSON object on stdout. Definition errors fail loudly here so a
 * broken file is never registered half-way.
 */
public final class Commands {
    private Commands() {
    }

    public static final int MAX_COMMAND_NAME_BYTES = 64;
    public static final int MAX_DEFINITION_BYTES = 64 * 1024;
    public static final int DEFAULT_COMMAND_TIME_MS = 30000;
    public static final int MAX_COMMAND_TIME_MS = 600000;
    /** The registered spec timeout carries the invocation-budget grace on
     * top of the program's own timeout. */
    public static final int SPEC_TIMEOUT_GRACE_MS = 5000;

    private static final Pattern COMMAND_NAME_RE =
            Pattern.compile("^[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)+$");
    private static final List<String> RESERVED_PREFIXES = List.of("system.", "file.", "device.", "link.");
    private static final Set<String> DEFINITION_KEYS =
            Set.of("description", "exec", "required", "optional", "timeout_ms");
    private static final List<String> PARAM_TYPES =
            List.of("string", "integer", "number", "boolean", "object", "array");

    static void log(String message) {
        System.err.println("musegadget: " + message);
    }

    private static InvalidCommand invalidf(String format, Object... args) {
        return new InvalidCommand(String.format(java.util.Locale.ROOT, format, args));
    }

    /** Validates one definition object (Go: ParseDropIn). */
    public static DropInCommand parseDropIn(String name, Map<String, Object> data) {
        if (name.getBytes(StandardCharsets.UTF_8).length > MAX_COMMAND_NAME_BYTES
                || !COMMAND_NAME_RE.matcher(name).matches()) {
            throw invalidf("the file name must be the command name, like sensors.read.json "
                    + "(lowercase words joined by dots)");
        }
        for (String prefix : RESERVED_PREFIXES) {
            if (name.startsWith(prefix)) {
                throw invalidf("names starting with %s are reserved", String.join(", ", RESERVED_PREFIXES));
            }
        }
        List<String> unknown = new ArrayList<>();
        for (String key : data.keySet()) {
            if (!DEFINITION_KEYS.contains(key)) {
                unknown.add(key);
            }
        }
        if (!unknown.isEmpty()) {
            Collections.sort(unknown);
            throw invalidf("unknown keys: %s", String.join(", ", unknown));
        }
        String description = WireJson.asString(data.get("description"));
        if (description == null || description.trim().isEmpty()) {
            throw invalidf("description is required");
        }
        List<String> argv = parseArgv(data.get("exec"));
        List<Param> required = parseParams(data, "required");
        List<Param> optional = parseParams(data, "optional");
        List<String> both = overlapNames(required, optional);
        if (!both.isEmpty()) {
            throw invalidf("both required and optional: %s", String.join(", ", both));
        }
        int timeoutMs = DEFAULT_COMMAND_TIME_MS;
        if (data.containsKey("timeout_ms")) {
            Object raw = data.get("timeout_ms");
            Long value = raw instanceof JNum n && n.isIntegral() ? safeLong(n) : null;
            if (value == null || value < 1 || value > MAX_COMMAND_TIME_MS) {
                throw invalidf("timeout_ms must be an integer from 1 to %d", MAX_COMMAND_TIME_MS);
            }
            timeoutMs = value.intValue();
        }
        return new DropInCommand(name, description, argv, required, optional, timeoutMs);
    }

    private static Long safeLong(JNum n) {
        try {
            return n.longValue();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static List<String> parseArgv(Object raw) {
        List<Object> list = WireJson.asSlice(raw);
        if (list == null || list.isEmpty()) {
            throw invalidf("exec must be a list of strings: the program and its arguments");
        }
        List<String> argv = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof String text) || text.isEmpty()) {
                throw invalidf("exec must be a list of strings: the program and its arguments");
            }
            argv.add(text);
        }
        if (!Path.of(argv.get(0)).isAbsolute()) {
            throw invalidf("exec must start with the program's absolute path");
        }
        return argv;
    }

    private static List<Param> parseParams(Map<String, Object> data, String key) {
        if (!data.containsKey(key)) {
            return List.of();
        }
        Map<String, Object> specs = WireJson.asMap(data.get(key));
        if (specs == null) {
            throw invalidf("%s must be an object of parameter specs", key);
        }
        // The reference parses definitions into a Go/Python map, so the
        // parameter order that reaches the spec is alphabetical.
        List<String> names = new ArrayList<>(specs.keySet());
        Collections.sort(names);
        List<Param> params = new ArrayList<>();
        for (String name : names) {
            Map<String, Object> entry = WireJson.asMap(specs.get(name));
            if (entry == null || entry.size() != 2) {
                throw paramsError(key, name);
            }
            Object typeRaw = entry.get("type");
            Object descRaw = entry.get("description");
            String paramType = WireJson.asString(typeRaw);
            boolean valid = entry.containsKey("type") && entry.containsKey("description")
                    && paramType != null && descRaw instanceof String
                    && PARAM_TYPES.contains(paramType);
            if (!valid) {
                throw paramsError(key, name);
            }
            params.add(new Param(name, new ParamSpec(paramType, (String) descRaw)));
        }
        return params;
    }

    private static InvalidCommand paramsError(String key, String name) {
        return invalidf("%s.%s must be {\"type\": ..., \"description\": ...} with type one of %s",
                key, name, String.join(", ", PARAM_TYPES));
    }

    private static List<String> overlapNames(List<Param> required, List<Param> optional) {
        Set<String> optionalSet = new TreeSet<>();
        for (Param p : optional) {
            optionalSet.add(p.name);
        }
        List<String> both = new ArrayList<>();
        for (Param p : required) {
            if (optionalSet.contains(p.name)) {
                both.add(p.name);
            }
        }
        Collections.sort(both);
        return both;
    }

    /**
     * Loads every valid definition in the directory; invalid files are
     * logged and skipped so one bad file never breaks the rest.
     * (Go: LoadCommands.)
     */
    public static List<DropInCommand> loadCommands(String directory) {
        Path dir = Path.of(directory);
        if (!Files.isDirectory(dir)) {
            // A missing directory is silent in the reference.
            if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
                log("cannot list commands directory " + directory + ": not a directory");
            }
            return List.of();
        }
        try {
            if (isRootUser() && !rootOwnedOnly(dir)) {
                log("commands directory " + directory
                        + " must be owned by root and not group- or world-writable; ignoring it");
                return List.of();
            }
        } catch (IOException e) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        try (Stream<Path> stream = Files.list(dir)) {
            stream.forEach(p -> names.add(p.getFileName().toString()));
        } catch (IOException e) {
            log("cannot list commands directory " + directory + ": " + e.getMessage());
            return List.of();
        }
        Collections.sort(names);
        List<DropInCommand> commands = new ArrayList<>();
        for (String filename : names) {
            if (!filename.endsWith(".json")) {
                continue;
            }
            try {
                commands.add(loadCommandFile(dir.resolve(filename), filename));
            } catch (InvalidCommand e) {
                log("ignoring command file " + filename + ": " + e.getMessage());
            } catch (RuntimeException e) {
                log("ignoring command file " + filename + ": " + e.getMessage());
            }
        }
        return commands;
    }

    static boolean isRootUser() {
        // Java has no geteuid; the user.name property is the closest
        // portable signal and is exact for the root-run service case.
        return "root".equals(System.getProperty("user.name"));
    }

    static boolean rootOwnedOnly(Path path) throws IOException {
        PosixFileAttributes attrs =
                Files.readAttributes(path, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        Set<PosixFilePermission> perms = attrs.permissions();
        return attrs.owner().getName().equals("root")
                && !perms.contains(PosixFilePermission.GROUP_WRITE)
                && !perms.contains(PosixFilePermission.OTHERS_WRITE);
    }

    private static DropInCommand loadCommandFile(Path path, String filename) {
        PosixFileAttributes attrs;
        try {
            attrs = Files.readAttributes(path, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException e) {
            throw invalidf("can't read it: %s", e.getMessage());
        }
        if (attrs.isSymbolicLink()) {
            // The reference opens with O_NOFOLLOW.
            throw invalidf("can't read it: too many levels of symbolic links");
        }
        if (!attrs.isRegularFile()) {
            throw invalidf("not a regular file");
        }
        try {
            if (isRootUser() && !rootOwnedOnly(path)) {
                throw invalidf("must be owned by root and writable only by root");
            }
        } catch (IOException e) {
            throw invalidf("can't read it: %s", e.getMessage());
        }
        byte[] raw;
        try {
            raw = Files.readAllBytes(path);
        } catch (IOException e) {
            throw invalidf("can't read it: %s", e.getMessage());
        }
        if (raw.length > MAX_DEFINITION_BYTES) {
            throw invalidf("larger than %d bytes", MAX_DEFINITION_BYTES);
        }
        Object value;
        try {
            value = WireJson.decode(raw);
        } catch (RuntimeException e) {
            throw invalidf("not valid JSON: %s", e.getMessage());
        }
        Map<String, Object> data = WireJson.asMap(value);
        if (data == null) {
            throw invalidf("the file must hold a JSON object");
        }
        String name = filename.substring(0, filename.length() - ".json".length());
        return parseDropIn(name, data);
    }

    // Referenced by rootOwnedOnly for the attribute view type; kept to
    // document that POSIX attributes are what the trust check reads.
    @SuppressWarnings("unused")
    private static final Class<?> POSIX_VIEW = PosixFileAttributeView.class;
}
