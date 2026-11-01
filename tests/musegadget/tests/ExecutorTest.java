package musegadget.tests;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import musegadget.executor.Account;
import musegadget.executor.Commands;
import musegadget.executor.DropInCommand;
import musegadget.executor.Executor;
import musegadget.executor.FileOps;
import musegadget.wirejson.JNum;
import musegadget.wirejson.WireJson;

/** Port of the Go executor tests: built-ins, fileops, drop-in validation. */
public final class ExecutorTest {
    private ExecutorTest() {
    }

    public static void runAll() throws Exception {
        systemRun();
        systemRunTimeout();
        fileWriteAndRead();
        dropInCommand();
        parseDropInValidation();
        clip();
        accountCurrent();
    }

    private static Map<String, Object> resultPayload(Map<String, Object> result) {
        Check.eq(Boolean.TRUE, result.get("ok"), "result ok: " + WireJson.marshal(result));
        Object payload = result.get("payload");
        if (payload instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> map = (Map<String, Object>) payload;
            return map;
        }
        // Obj payloads round-trip through the wire form, like the Go test.
        return WireJson.decodeMap(WireJson.marshal(payload));
    }

    private static Map<String, Object> payloadAsMap(Object payload) {
        return WireJson.decodeMap(WireJson.marshal(payload));
    }

    private static String resultError(Map<String, Object> result) {
        Check.eq(Boolean.FALSE, result.get("ok"), "result not ok");
        return WireJson.asString(result.get("error"));
    }

    private static Executor testExecutor(Path home) {
        Account account = new Account("tester", uid(), gid(), home.toString(), List.of());
        return new Executor(account, List.of());
    }

    private static int uid() {
        Account current = Account.current();
        return current.uid;
    }

    private static int gid() {
        Account current = Account.current();
        return current.gid;
    }

    private static void accountCurrent() {
        Account current = Account.current();
        Check.notNull(current.name, "current account name");
        Check.isFalse(current.name.isEmpty(), "current account name non-empty");
        if (Files.exists(Path.of("/etc/passwd"))) {
            Account looked = Account.lookup(current.name);
            Check.eq(current.name, looked.name, "lookup round trip");
        }
    }

    private static void systemRun() throws Exception {
        Executor executor = testExecutor(Files.createTempDirectory("mg-home"));
        Map<String, Object> payload = resultPayload(executor.run("system.run",
                Map.of("command", "echo hello; echo oops >&2; exit 3"), null));
        Check.eq("hello\n", payload.get("stdout"), "stdout");
        Check.eq("oops\n", payload.get("stderr"), "stderr");
        Check.eq(new JNum("3"), payload.get("exit_code"), "exit_code");
        Check.eq(Boolean.FALSE, payload.get("timed_out"), "timed_out");
        Check.isTrue(payload.containsKey("duration_ms"), "duration_ms present");
        Check.eq("command is required",
                resultError(executor.run("system.run", Map.of("command", "  "), null)), "blank command");
        Check.eq("unsupported command: nope.nope",
                resultError(executor.run("nope.nope", Map.of(), null)), "unknown command");
    }

    private static void systemRunTimeout() throws Exception {
        Executor executor = testExecutor(Files.createTempDirectory("mg-home"));
        Map<String, Object> result = executor.run("system.run",
                Map.of("command", "sleep 30", "timeout_ms", new JNum("150")), null);
        Map<String, Object> payload = payloadAsMap(result.get("payload"));
        Check.eq(Boolean.TRUE, result.get("ok"), "timeout result ok");
        Check.eq(Boolean.TRUE, payload.get("timed_out"), "timed_out true");
    }

    private static Map<String, Object> writeChunk(Map<String, Object> params) {
        FileOps.OpResult result = FileOps.fileWrite(params);
        if (result.error() != null) {
            throw new AssertionError("fileWrite: " + result.error());
        }
        return payloadAsMap(result.payload());
    }

    private static Map<String, Object> readChunk(Map<String, Object> params) {
        FileOps.OpResult result = FileOps.fileRead(params);
        if (result.error() != null) {
            throw new AssertionError("fileRead: " + result.error());
        }
        return payloadAsMap(result.payload());
    }

    private static void fileWriteAndRead() throws Exception {
        Path dir = Files.createTempDirectory("mg-files");
        String path = dir.resolve("sub").resolve("file.bin").toString();
        byte[] content = "hello musegadget world".getBytes(StandardCharsets.UTF_8);
        String digestHex = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));

        Map<String, Object> first = writeChunk(Map.of(
                "path", path, "offset", new JNum("0"), "create_parents", true,
                "data_b64", Base64.getEncoder().encodeToString(java.util.Arrays.copyOf(content, 5))));
        Check.eq(Boolean.FALSE, first.get("complete"), "first chunk complete");
        Check.eq(new JNum("5"), first.get("received"), "first chunk received");

        Map<String, Object> second = writeChunk(Map.of(
                "path", path, "offset", new JNum("5"), "final", true, "sha256", digestHex,
                "data_b64", Base64.getEncoder().encodeToString(
                        java.util.Arrays.copyOfRange(content, 5, content.length))));
        Check.eq(Boolean.TRUE, second.get("complete"), "final complete");
        Check.eq(new JNum("22"), second.get("size"), "final size");
        Check.eq(digestHex, second.get("sha256"), "final sha256");

        FileOps.OpResult noOverwrite = FileOps.fileWrite(Map.of(
                "path", path, "offset", new JNum("0"), "final", true, "overwrite", false,
                "data_b64", Base64.getEncoder().encodeToString(new byte[]{'x'})));
        Check.eq("file exists and overwrite is false", noOverwrite.error(), "overwrite=false");

        FileOps.OpResult wrongOffset = FileOps.fileWrite(Map.of(
                "path", path, "offset", new JNum("3"),
                "data_b64", Base64.getEncoder().encodeToString(new byte[]{'x'})));
        Check.eq("no write in progress; start at offset 0", wrongOffset.error(), "offset error");

        Map<String, Object> got = readChunk(Map.of("path", path, "limit", new JNum("10")));
        Check.eq(Boolean.FALSE, got.get("eof"), "first read eof");
        Check.eq(new JNum("10"), got.get("next_offset"), "first read next_offset");
        Check.eq("hello muse",
                new String(Base64.getDecoder().decode((String) got.get("data_b64")), StandardCharsets.UTF_8),
                "first read data");
        got = readChunk(Map.of("path", path, "offset", new JNum("10")));
        Check.eq(Boolean.TRUE, got.get("eof"), "second read eof");
        Check.eq("gadget world",
                new String(Base64.getDecoder().decode((String) got.get("data_b64")), StandardCharsets.UTF_8),
                "second read data");

        FileOps.OpResult relative = FileOps.fileRead(Map.of("path", "relative/path"));
        Check.eq("path must be an absolute path", relative.error(), "relative path");
    }

    private static void dropInCommand() throws Exception {
        Path dir = Files.createTempDirectory("mg-commands");
        // The reference refuses group/world-writable commands directories
        // when running as root.
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxr-xr-x"));
        String definition = """
                {
                  "description": "Echo the checked params back.",
                  "exec": ["/bin/cat"],
                  "required": {"msg": {"type": "string", "description": "Message."}},
                  "optional": {"count": {"type": "integer", "description": "Count."}},
                  "timeout_ms": 5000
                }
                """;
        Path echoFile = dir.resolve("test.echo.json");
        Files.writeString(echoFile, definition);
        Files.setPosixFilePermissions(echoFile, PosixFilePermissions.fromString("rw-r--r--"));
        Path brokenFile = dir.resolve("test.broken.json");
        Files.writeString(brokenFile, "{\"description\": \"\", \"exec\": [\"relative/path\"]}");
        Files.setPosixFilePermissions(brokenFile, PosixFilePermissions.fromString("rw-r--r--"));

        List<DropInCommand> commands = Commands.loadCommands(dir.toString());
        Check.eq(1, commands.size(), "loaded count");
        Check.eq("test.echo", commands.get(0).name, "loaded name");

        Account account = new Account("tester", uid(), gid(),
                Files.createTempDirectory("mg-home").toString(), List.of());
        Executor executor = new Executor(account, commands);
        Map<String, Object> specs = executor.specs("homelink-000001", "Test", "0.1.0");
        Check.isTrue(specs.containsKey("test.echo"), "drop-in in specs");
        Map<String, Object> spec = payloadAsMap(specs.get("test.echo"));
        Check.eq(new JNum("10000"), spec.get("timeout_ms"), "spec timeout 5000 + grace");

        Map<String, Object> result = executor.run("test.echo",
                Map.of("msg", "hi", "count", new JNum("2"), "extra", "dropped"), null);
        Map<String, Object> payload = payloadAsMap(result.get("payload"));
        Check.eq("hi", payload.get("msg"), "echo msg");
        Check.eq(new JNum("2"), payload.get("count"), "echo count");
        Check.isFalse(payload.containsKey("extra"), "undeclared param dropped");

        Check.eq("msg is required", resultError(executor.run("test.echo", Map.of(), null)), "required");
        Check.eq("msg must be a string",
                resultError(executor.run("test.echo", Map.of("msg", new JNum("1")), null)), "type");
        Check.eq("count must be an integer",
                resultError(executor.run("test.echo", Map.of("msg", "x", "count", true), null)), "bool-as-int");
    }

    private static void parseDropInValidation() {
        boolean threw = false;
        try {
            Commands.parseDropIn("System.Run", Map.of());
        } catch (RuntimeException e) {
            threw = true;
        }
        Check.isTrue(threw, "uppercase name rejected");
        try {
            Commands.parseDropIn("system.x", Map.of(
                    "description", "d", "exec", List.of("/bin/true")));
            throw new AssertionError("reserved prefix accepted");
        } catch (RuntimeException e) {
            Check.isTrue(e.getMessage().contains("reserved"), "reserved message: " + e.getMessage());
        }
        try {
            Commands.parseDropIn("ok.name", Map.of(
                    "description", "d", "exec", List.of("/bin/true"), "bogus", 1L));
            throw new AssertionError("unknown keys accepted");
        } catch (RuntimeException e) {
            Check.isTrue(e.getMessage().contains("unknown keys: bogus"),
                    "unknown keys message: " + e.getMessage());
        }
    }

    private static void clip() {
        Executor.Clip ascii = Executor.clip("a".repeat(Executor.MAX_OUTPUT_BYTES + 50)
                .getBytes(StandardCharsets.UTF_8));
        Check.isTrue(ascii.cut(), "ascii cut");
        Check.eq(Executor.MAX_OUTPUT_BYTES, ascii.text().length(), "ascii length");
        Executor.Clip unicode = Executor.clip("あ".repeat(40000).getBytes(StandardCharsets.UTF_8));
        Check.isTrue(unicode.cut(), "unicode cut");
        Check.isTrue(Executor.jsonEscapedLen(unicode.text()) <= Executor.MAX_OUTPUT_BYTES,
                "unicode escaped length");
        Executor.Clip shortClip = Executor.clip("short".getBytes(StandardCharsets.UTF_8));
        Check.isFalse(shortClip.cut(), "short not cut");
        Check.eq("short", shortClip.text(), "short text");
    }
}
