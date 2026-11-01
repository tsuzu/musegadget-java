package musegadget.executor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

import musegadget.MuseGadgetException;

/**
 * The account commands run as; mirrors executor.Account in the Go port.
 *
 * <p>Go resolves accounts with os/user (cgo or /etc/passwd). Java has no
 * equivalent, so this port parses /etc/passwd (and /etc/group for the
 * group list) directly and falls back to the {@code user.name} /
 * {@code user.home} system properties.
 *
 * <p>DIFFERENCE from Go/Python: the Go executor drops privileges in the
 * child process (setuid/setgid via SysProcAttr.Credential) when the
 * service runs as root. Pure Java cannot setuid a child process, so this
 * port never switches the child's uid/gid: children run with the JVM's
 * own credentials, with only the environment (HOME/USER/LOGNAME/PATH)
 * shaped after the account. See Executor.
 */
public final class Account {
    public final String name;
    public final int uid;
    public final int gid;
    public final String home;
    public final List<Integer> groups;

    public Account(String name, int uid, int gid, String home, List<Integer> groups) {
        this.name = name;
        this.uid = uid;
        this.gid = gid;
        this.home = home;
        this.groups = groups == null ? List.of() : List.copyOf(groups);
    }

    /** Resolves a user name from /etc/passwd, mirroring user.Lookup. */
    public static Account lookup(String name) {
        Account account = fromPasswd(name);
        if (account == null) {
            throw new MuseGadgetException("user: unknown user " + name);
        }
        return account;
    }

    /** Resolves the process's own account, mirroring user.Current. */
    public static Account current() {
        String user = System.getProperty("user.name", "");
        Account account = user.isEmpty() ? null : fromPasswd(user);
        if (account != null) {
            return account;
        }
        String home = System.getProperty("user.home", "");
        return new Account(user, -1, -1, home, List.of());
    }

    private static Account fromPasswd(String name) {
        List<String> lines;
        try {
            lines = Files.readAllLines(Path.of("/etc/passwd"));
        } catch (IOException e) {
            return null;
        }
        for (String line : lines) {
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            String[] f = line.split(":", -1);
            if (f.length < 6 || !f[0].equals(name)) {
                continue;
            }
            try {
                int uid = Integer.parseInt(f[2].trim());
                int gid = Integer.parseInt(f[3].trim());
                return new Account(name, uid, gid, f[5], groupsOf(name, gid));
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    private static List<Integer> groupsOf(String name, int primaryGid) {
        LinkedHashSet<Integer> groups = new LinkedHashSet<>();
        groups.add(primaryGid);
        try {
            for (String line : Files.readAllLines(Path.of("/etc/group"))) {
                String[] f = line.split(":", -1);
                if (f.length < 4) {
                    continue;
                }
                int gid;
                try {
                    gid = Integer.parseInt(f[2].trim());
                } catch (NumberFormatException e) {
                    continue;
                }
                if (f[3].isEmpty()) {
                    continue;
                }
                for (String member : f[3].split(",")) {
                    if (member.trim().equals(name)) {
                        groups.add(gid);
                    }
                }
            }
        } catch (IOException e) {
            // Groups are best-effort; the primary group is already in.
        }
        return new ArrayList<>(groups);
    }
}
