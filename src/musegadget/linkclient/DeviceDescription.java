package musegadget.linkclient;

import java.util.Map;

import musegadget.wirejson.Obj;

/**
 * Describes the device registered with Muse each session. Mirrors
 * linkclient.DeviceDescription in the Go port.
 */
public final class DeviceDescription {
    public final String nodeId;
    public final String displayName;
    public final String version;
    /** commands_v2: name -> spec. */
    public final Map<String, Object> commands;

    public DeviceDescription(String nodeId, String displayName, String version, Map<String, Object> commands) {
        this.nodeId = nodeId;
        this.displayName = displayName;
        this.version = version;
        this.commands = commands;
    }

    /** Builds the link.register params, in the reference's order. */
    public Obj registerParams() {
        return new Obj()
                .set("node_id", nodeId)
                .set("display_name", displayName)
                .set("platform", "linux")
                .set("version", version)
                .set("device_family", "homehub")
                .set("model_id", "linux")
                .set("is_wakeup_supported", false)
                .set("commands_v2", commands);
    }

    /** Builds the link.register control message. */
    public Obj registerMessage(String requestId) {
        return new Obj()
                .set("type", "req")
                .set("id", requestId)
                .set("method", "link.register")
                .set("params", registerParams());
    }
}
