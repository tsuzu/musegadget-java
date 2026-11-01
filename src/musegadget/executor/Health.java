package musegadget.executor;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import musegadget.wirejson.Obj;

/**
 * The device.health command, mirroring the reference's /proc and /sys
 * reads (Go: executor/health.go).
 */
public final class Health {
    private Health() {
    }

    public static Obj deviceHealth() {
        Obj health = new Obj();
        health.set("version", Executor.VERSION);
        try {
            String hostname = InetAddress.getLocalHost().getHostName();
            if (hostname != null && !hostname.isEmpty()) {
                health.set("hostname", hostname);
            }
        } catch (Exception ignored) {
            // Optional field, as in the reference.
        }
        String uptimeRaw = readOrNull("/proc/uptime");
        if (uptimeRaw != null) {
            String[] fields = uptimeRaw.trim().split("\\s+");
            if (fields.length > 0) {
                try {
                    double uptime = Double.parseDouble(fields[0]);
                    health.set("uptime_s", (long) uptime);
                } catch (NumberFormatException ignored) {
                }
            }
        }
        String loadRaw = readOrNull("/proc/loadavg");
        if (loadRaw != null) {
            String[] fields = loadRaw.trim().split("\\s+");
            if (fields.length >= 3) {
                List<Object> load = new ArrayList<>();
                boolean ok = true;
                for (int i = 0; i < 3; i++) {
                    try {
                        load.add(roundTo(Double.parseDouble(fields[i]), 2));
                    } catch (NumberFormatException e) {
                        ok = false;
                        break;
                    }
                }
                if (ok) {
                    health.set("load", load);
                }
            }
        }
        String memRaw = readOrNull("/proc/meminfo");
        if (memRaw != null) {
            java.util.Map<String, Long> meminfo = new java.util.HashMap<>();
            for (String line : memRaw.split("\n")) {
                int colon = line.indexOf(':');
                if (colon < 0) {
                    continue;
                }
                String[] fields = line.substring(colon + 1).trim().split("\\s+");
                if (fields.length == 0 || fields[0].isEmpty()) {
                    continue;
                }
                try {
                    meminfo.put(line.substring(0, colon).trim(), Long.parseLong(fields[0]));
                } catch (NumberFormatException ignored) {
                }
            }
            Long total = meminfo.get("MemTotal");
            Long available = meminfo.get("MemAvailable");
            if (total != null && available != null) {
                health.set("memory_mb", new Obj()
                        .set("total", total / 1024)
                        .set("available", available / 1024));
            }
        }
        try {
            FileStore store = Files.getFileStore(Path.of("/"));
            double total = store.getTotalSpace() / 1e9;
            // Go uses Statfs Bavail (unprivileged free); getUsableSpace is
            // the Java equivalent.
            double free = store.getUsableSpace() / 1e9;
            health.set("disk_gb", new Obj()
                    .set("total", roundTo(total, 1))
                    .set("free", roundTo(free, 1)));
        } catch (IOException ignored) {
        }
        String tempRaw = readOrNull("/sys/class/thermal/thermal_zone0/temp");
        if (tempRaw != null) {
            try {
                long milliDegrees = Long.parseLong(tempRaw.trim());
                health.set("temperature_c", milliDegrees / 1000.0);
            } catch (NumberFormatException ignored) {
            }
        }
        String modelRaw = readOrNull("/proc/device-tree/model");
        if (modelRaw != null) {
            String model = modelRaw.replaceAll("^[\\u0000\\n]+|[\\u0000\\n]+$", "");
            if (!model.isEmpty()) {
                health.set("model", model);
            }
        }
        return health;
    }

    private static String readOrNull(String path) {
        try {
            return Files.readString(Path.of(path));
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** Rounds like Python's round(): half to even. */
    public static double roundTo(double value, int digits) {
        double scale = Math.pow(10, digits);
        return Math.rint(value * scale) / scale;
    }
}
