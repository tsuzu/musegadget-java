package musegadget.cli;

import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.net.UnixDomainSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import musegadget.MuseGadgetException;
import musegadget.config.Config;
import musegadget.executor.Account;
import musegadget.executor.Commands;
import musegadget.executor.Executor;
import musegadget.identity.Identity;
import musegadget.service.LocalImage;
import musegadget.service.PairFlow;
import musegadget.service.Service;
import musegadget.wirejson.Obj;
import musegadget.wirejson.WireJson;

/**
 * The {@code musegadget} command line: pair, run, send-user-msg, info
 * and unpair subcommands. Port of the Go cmd/musegadget/main.go (itself
 * a port of the reference cli.py). Wording and exit codes match the Go
 * version. (The reference's voice-call and doctor subcommands are out
 * of scope for the minimal client, as in the Go port.)
 */
public final class Main {
    private Main() {
    }

    private static final int MAX_IMAGE_BYTES = 2 * 1024 * 1024;

    public static void main(String[] args) {
        System.exit(run(args));
    }

    public static int run(String[] args) {
        if (args.length == 0) {
            System.err.println("usage: musegadget <pair|run|send-user-msg|info|unpair> [flags]");
            return 2;
        }
        switch (args[0]) {
            case "pair":
                return cmdPair(tail(args));
            case "run":
                return cmdRun(tail(args));
            case "send-user-msg":
                return cmdSendUserMsg(tail(args));
            case "info":
                return cmdInfo(tail(args));
            case "unpair":
                return cmdUnpair(tail(args));
            default:
                System.err.println("unknown subcommand: " + args[0]);
                return 2;
        }
    }

    private static String[] tail(String[] args) {
        String[] rest = new String[args.length - 1];
        System.arraycopy(args, 1, rest, 0, rest.length);
        return rest;
    }

    /**
     * The configured SDK token, or "" (printing why a malformed one is
     * being ignored, as the reference does).
     */
    private static String sdkToken() {
        try {
            String token = Config.sdkToken(Config.stateDir());
            return token == null ? "" : token;
        } catch (RuntimeException e) {
            System.err.println("musegadget: running without an SDK token: " + e.getMessage());
            return "";
        }
    }

    private static Identity loadIdentity() {
        return Identity.loadOrCreate(Config.stateDir());
    }

    // ------------------------------------------------------------ pair

    private static int cmdPair(String[] args) {
        int timeout = PairFlow.DEFAULT_SETUP_WINDOW_S;
        boolean force = false;
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            String name = flagName(arg);
            String inline = flagInlineValue(arg);
            if (name == null) {
                System.err.println("unexpected argument: " + arg);
                return 2;
            }
            switch (name) {
                case "timeout" -> {
                    String value = inline != null ? inline : nextArg(args, ++i);
                    if (value == null) {
                        System.err.println("flag needs an argument: -timeout");
                        return 2;
                    }
                    try {
                        timeout = Integer.parseInt(value);
                    } catch (NumberFormatException e) {
                        System.err.println("invalid value \"" + value + "\" for flag -timeout: not an integer");
                        return 2;
                    }
                }
                case "force" -> {
                    if (inline != null) {
                        force = Boolean.parseBoolean(inline);
                    } else {
                        force = true;
                    }
                }
                default -> {
                    System.err.println("flag provided but not defined: -" + name);
                    return 2;
                }
            }
        }
        Identity id;
        try {
            id = loadIdentity();
        } catch (RuntimeException e) {
            System.err.println(e.getMessage());
            return 1;
        }
        PairFlow.Options options = new PairFlow.Options();
        options.identity = id;
        options.sdkToken = sdkToken();
        options.timeout = java.time.Duration.ofSeconds(timeout);
        options.force = force;
        options.onOpen = window -> {
            if (!window.hasSdkToken()) {
                System.err.println("No SDK token yet. Get one at gadgets.muse.ai and run "
                        + "`bash install.sh --sdk-token mgst_…`; gadgets without one will stop pairing.");
            }
            System.out.println("Setup open for " + (window.timeoutS() / 60)
                    + " minutes. In the Muse app, add a device");
            System.out.println("and choose " + window.bleName() + ".");
        };
        PairFlow.PairOutcome outcome;
        try {
            outcome = PairFlow.pair(options);
        } catch (RuntimeException e) {
            // Includes the BLE stub's ErrUnavailable on builds with no
            // GATT server: pair reports it honestly rather than opening
            // a window that does not exist.
            System.err.println(e.getMessage());
            return 1;
        }
        switch (outcome) {
            case PAIRED:
                System.out.println("Paired.");
                return 0;
            case ALREADY_PAIRED:
                System.err.println("Already paired. Run `musegadget unpair` first, or pass --force.");
                return 1;
            case INVALID_SDK_TOKEN:
                System.err.println("Can't pair: the SDK token is not valid; copy it again from gadgets.muse.ai.");
                return 1;
            case WINDOW_CLOSED:
            default:
                System.err.println("Setup window closed without pairing.");
                return 1;
        }
    }

    // ------------------------------------------------------------ run

    private static int cmdRun(String[] args) {
        String runAs = "";
        for (int i = 0; i < args.length; i++) {
            String name = flagName(args[i]);
            String inline = flagInlineValue(args[i]);
            if (name == null) {
                System.err.println("unexpected argument: " + args[i]);
                return 2;
            }
            if (name.equals("run-as")) {
                String value = inline != null ? inline : nextArg(args, ++i);
                if (value == null) {
                    System.err.println("flag needs an argument: -run-as");
                    return 2;
                }
                runAs = value;
            } else {
                System.err.println("flag provided but not defined: -" + name);
                return 2;
            }
        }
        Account account;
        // Go checks os.Geteuid() == 0; Java has no geteuid, so the
        // user.name property stands in (exact for the root-run service).
        if ("root".equals(System.getProperty("user.name"))) {
            if (runAs.isEmpty()) {
                System.err.println("Pass --run-as ACCOUNT (the account whose permissions commands get).");
                return 1;
            }
            try {
                account = Account.lookup(runAs);
            } catch (RuntimeException e) {
                System.err.println("Account '" + runAs + "' does not exist. Create it, or pass --run-as.");
                return 1;
            }
        } else {
            try {
                account = Account.current();
            } catch (RuntimeException e) {
                System.err.println(e.getMessage());
                return 1;
            }
        }
        Identity id;
        try {
            id = loadIdentity();
        } catch (RuntimeException e) {
            System.err.println(e.getMessage());
            return 1;
        }
        System.out.println("musegadget: musegadget " + Executor.VERSION + ": commands run as " + account.name);
        Service service = new Service(id,
                new Executor(account, Commands.loadCommands(Config.commandsDir())), sdkToken());
        Runtime.getRuntime().addShutdownHook(new Thread(service::stop));
        try {
            service.run();
        } catch (IOException | RuntimeException e) {
            System.err.println(e.getMessage());
            return 1;
        }
        return 0;
    }

    // ------------------------------------------------------------ send-user-msg

    private static final Map<String, String> IMAGE_TYPES = Map.of(
            ".jpg", "image/jpeg", ".jpeg", "image/jpeg", ".png", "image/png",
            ".gif", "image/gif", ".webp", "image/webp");

    static String commas(long n) {
        String text = Long.toString(n);
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            if (i > 0 && (text.length() - i) % 3 == 0) {
                out.append(',');
            }
            out.append(text.charAt(i));
        }
        return out.toString();
    }

    /**
     * Validates and reads a --image file the way the reference CLI
     * does, printing the reason and returning null on failure.
     */
    private static LocalImage readImageArg(String path) {
        Path p = Path.of(path);
        String name = p.getFileName() == null ? path : p.getFileName().toString();
        String fileName = p.getFileName() == null ? "" : p.getFileName().toString();
        int dot = fileName.lastIndexOf('.');
        String ext = dot >= 0 ? fileName.substring(dot).toLowerCase(Locale.ROOT) : "";
        String mimeType = IMAGE_TYPES.get(ext);
        if (mimeType == null) {
            System.err.println(name + " is not a JPEG, PNG, GIF or WebP image");
            return null;
        }
        String tooBig = "images must be 2 MiB (" + commas(MAX_IMAGE_BYTES) + " bytes) or less";
        long size;
        try {
            if (!Files.isRegularFile(p)) {
                if (!Files.exists(p)) {
                    throw new IOException("no such file or directory");
                }
                System.err.println(name + " is not a regular file");
                return null;
            }
            size = Files.size(p);
        } catch (IOException e) {
            System.err.println("Could not read " + path + ": " + e.getMessage());
            return null;
        }
        if (size > MAX_IMAGE_BYTES) {
            System.err.println(name + " is " + commas(size) + " bytes; " + tooBig);
            return null;
        }
        byte[] data;
        try (var in = Files.newInputStream(p)) {
            data = in.readNBytes(MAX_IMAGE_BYTES + 1);
        } catch (IOException e) {
            System.err.println("Could not read " + path + ": " + e.getMessage());
            return null;
        }
        if (data.length == 0) {
            System.err.println(name + " is empty");
            return null;
        }
        if (data.length > MAX_IMAGE_BYTES) {
            System.err.println(name + " is over the limit; " + tooBig);
            return null;
        }
        return new LocalImage(mimeType, data, name);
    }

    private static int cmdSendUserMsg(String[] args) {
        String sessionID = "";
        String imagePath = "";
        List<String> words = new ArrayList<>();
        // Flags may come after the message words in the reference
        // (argparse accepts them anywhere), so scan every argument.
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            String name = flagName(arg);
            String inline = flagInlineValue(arg);
            if (name != null && (name.equals("session-id") || name.equals("image"))) {
                String value = inline != null ? inline : nextArg(args, ++i);
                if (value == null) {
                    System.err.println("flag needs an argument: -" + name);
                    return 2;
                }
                if (name.equals("session-id")) {
                    sessionID = value;
                } else {
                    imagePath = value;
                }
            } else if (name != null && !arg.equals("-")) {
                System.err.println("flag provided but not defined: -" + name);
                return 2;
            } else {
                words.add(arg);
            }
        }
        String message;
        if (words.size() == 1 && words.get(0).equals("-")) {
            try {
                message = new String(System.in.readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                message = "";
            }
        } else {
            message = String.join(" ", words);
        }
        Obj request = new Obj().set("message", message);
        if (!sessionID.isEmpty()) {
            request.set("session_id", sessionID);
        }
        if (!imagePath.isEmpty()) {
            LocalImage image = readImageArg(imagePath);
            if (image == null) {
                return 1;
            }
            request.set("image", new Obj()
                    .set("mime_type", image.mimeType)
                    .set("data_base64", Base64.getEncoder().encodeToString(image.data))
                    .set("filename", image.filename));
        }
        Map<String, Object> reply;
        try {
            reply = localRoundTrip(request);
        } catch (IOException | RuntimeException e) {
            System.err.println("Could not reach the musegadget service: " + e.getMessage());
            return 1;
        }
        if (!Boolean.TRUE.equals(reply.get("ok"))) {
            String reason = WireJson.asString(reply.get("error"));
            if (reason == null || reason.isEmpty()) {
                reason = new String(WireJson.marshal(reply), StandardCharsets.UTF_8);
            }
            System.err.println("Not delivered: " + reason);
            return 1;
        }
        System.out.println("Sent to your Muse.");
        return 0;
    }

    /**
     * Sends one request line to the running service and reads its
     * reply line, mirroring cmd_send_user_msg's socket handling in the
     * reference. (Go applies a 90s deadline; Java unix channels have no
     * deadline option — see LocalSocket.)
     */
    private static Map<String, Object> localRoundTrip(Obj request) throws IOException {
        try (SocketChannel conn = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            conn.connect(UnixDomainSocketAddress.of(Config.socketPath()));
            byte[] out = WireJson.marshal(request);
            ByteBuffer buffer = ByteBuffer.allocate(out.length + 1);
            buffer.put(out);
            buffer.put((byte) '\n');
            buffer.flip();
            while (buffer.hasRemaining()) {
                conn.write(buffer);
            }
            java.io.ByteArrayOutputStream line = new java.io.ByteArrayOutputStream();
            ByteBuffer chunk = ByteBuffer.allocate(8192);
            boolean any = false;
            while (true) {
                chunk.clear();
                int n = conn.read(chunk);
                if (n < 0) {
                    if (!any) {
                        throw new IOException("no response from the running musegadget service");
                    }
                    break;
                }
                any = true;
                chunk.flip();
                boolean done = false;
                while (chunk.hasRemaining()) {
                    byte b = chunk.get();
                    if (b == '\n') {
                        done = true;
                        break;
                    }
                    line.write(b);
                }
                if (done) {
                    break;
                }
            }
            try {
                return WireJson.decodeMap(line.toByteArray());
            } catch (RuntimeException e) {
                throw new IOException(e.getMessage(), e);
            }
        }
    }

    // ------------------------------------------------------------ info / unpair

    private static int cmdInfo(String[] args) {
        Identity id;
        try {
            id = loadIdentity();
        } catch (RuntimeException e) {
            System.err.println(e.getMessage());
            return 1;
        }
        Map<String, Object> pairing = Config.loadJSON(Config.PAIRING_FILE, Config.stateDir());
        String hint = "not valid";
        try {
            String token = Config.sdkToken(Config.stateDir());
            hint = Config.sdkTokenHint(token == null ? "" : token);
        } catch (RuntimeException ignored) {
            // hint stays "not valid", as in the Go port.
        }
        System.out.println("version:   " + Executor.VERSION);
        System.out.println("node id:   " + id.nodeID());
        System.out.println("BLE name:  " + id.bleName());
        System.out.println("SDK token: " + hint);
        if (pairing == null) {
            System.out.println("paired:    no");
            return 0;
        }
        String pairedWith = WireJson.asString(pairing.get("sdk_token_hint"));
        if (pairing.containsKey("sdk_token_hint") && pairedWith != null && !pairedWith.equals(hint)) {
            System.out.println("paired:    yes, with SDK token " + pairedWith
                    + "; run `musegadget pair --force` to use this one");
        } else {
            System.out.println("paired:    yes");
        }
        return 0;
    }

    private static int cmdUnpair(String[] args) {
        Config.deleteJSON(Config.PAIRING_FILE, Config.stateDir());
        System.out.println("Pairing removed. The device identity is kept.");
        return 0;
    }

    // ------------------------------------------------------------ flag helpers

    /** "-name"/"--name" -> "name"; anything else -> null. A lone "-" is a word. */
    private static String flagName(String arg) {
        if (arg == null || arg.length() < 2 || !arg.startsWith("-") || arg.equals("-")) {
            return null;
        }
        String body = arg.startsWith("--") ? arg.substring(2) : arg.substring(1);
        int eq = body.indexOf('=');
        return eq >= 0 ? body.substring(0, eq) : body;
    }

    private static String flagInlineValue(String arg) {
        if (arg == null) {
            return null;
        }
        String body = arg.startsWith("--") ? arg.substring(2)
                : arg.startsWith("-") ? arg.substring(1) : arg;
        int eq = body.indexOf('=');
        return eq >= 0 ? body.substring(eq + 1) : null;
    }

    private static String nextArg(String[] args, int i) {
        return i < args.length ? args[i] : null;
    }
}
