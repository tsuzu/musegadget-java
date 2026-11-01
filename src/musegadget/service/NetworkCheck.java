package musegadget.service;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import musegadget.ble.Network;

/**
 * Implements ble.Network the way musegadget.network does (Go:
 * service/network.go): online means api.muse.ai:443 accepts a TCP
 * connection (5s), and the current-connection entry comes from
 * NetworkManager (nmcli) when it can name the active SSID. wpa_cli
 * probing from the reference is not ported; the fallback label covers
 * systems without nmcli.
 */
public final class NetworkCheck implements Network {
    @Override
    public boolean isOnline() {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("api.muse.ai", 443), 5000);
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** The wifi_scan entry for the live connection, or null while offline. */
    @Override
    public Map<String, Object> currentConnectionEntry() {
        if (!isOnline()) {
            return null;
        }
        String ssid = currentSSID();
        if (ssid.isEmpty()) {
            ssid = "Use current connection";
        }
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("ssid", ssid);
        entry.put("rssi", -40L);
        entry.put("secure", false);
        return entry;
    }

    /** Asks nmcli for the active Wi-Fi SSID ("" when unknown). */
    public static String currentSSID() {
        try {
            Process process = new ProcessBuilder("nmcli", "-t", "-f", "ACTIVE,SSID",
                    "device", "wifi", "list", "--rescan", "no").start();
            byte[] out = process.getInputStream().readAllBytes();
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return "";
            }
            if (process.exitValue() != 0) {
                return "";
            }
            for (String line : new String(out, StandardCharsets.UTF_8).split("\n")) {
                int colon = line.indexOf(':');
                if (colon < 0) {
                    continue;
                }
                String active = line.substring(0, colon);
                String ssid = line.substring(colon + 1);
                if (active.equals("yes") && !ssid.isEmpty()) {
                    return unescapeNMCLI(ssid);
                }
            }
        } catch (IOException | RuntimeException e) {
            return "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        }
        return "";
    }

    /**
     * Reverses nmcli's terse-mode escaping (\: and \\), also accepting
     * the \xNN form wpa_cli's printf encoding uses.
     */
    public static String unescapeNMCLI(String text) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c != '\\' || i + 1 >= text.length()) {
                out.append(c);
                continue;
            }
            char next = text.charAt(i + 1);
            if (next == 'x' && i + 3 < text.length()) {
                try {
                    int value = Integer.parseInt(text.substring(i + 2, i + 4), 16);
                    out.append((char) value);
                    i += 3;
                    continue;
                } catch (NumberFormatException ignored) {
                }
            }
            out.append(next);
            i++;
        }
        return out.toString();
    }
}
