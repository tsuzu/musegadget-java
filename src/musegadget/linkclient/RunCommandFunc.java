package musegadget.linkclient;

import java.util.Map;

/**
 * Handles one command from Muse. Returns a result dict:
 * {"ok":true,"payload":{...}} or {"ok":false,"error":"..."}. timeoutMs
 * is the invoke's timeout, or null when Muse set none. Mirrors
 * linkclient.RunCommandFunc in the Go port.
 */
@FunctionalInterface
public interface RunCommandFunc {
    Map<String, Object> run(String name, Map<String, Object> params, Long timeoutMs);
}
