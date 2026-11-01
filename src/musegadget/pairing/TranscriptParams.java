package musegadget.pairing;

/** Fields of the canonical v5 transcript; mirrors Go's TranscriptParams. */
public final class TranscriptParams {
    public boolean community;
    public int authEpoch;
    public String policy;
    public String deviceId;
    public String nodeId;
    public String mac;
    public String firmwareVersion;
    /** Base64url of the raw 65-byte point. */
    public String mobilePub;
    public String devicePub;
    /** Base64url of 16 bytes. */
    public String mobileNonce;
    public String deviceNonce;

    public TranscriptParams() {
    }

    public TranscriptParams(boolean community, int authEpoch, String policy,
                            String deviceId, String nodeId, String mac, String firmwareVersion,
                            String mobilePub, String devicePub,
                            String mobileNonce, String deviceNonce) {
        this.community = community;
        this.authEpoch = authEpoch;
        this.policy = policy;
        this.deviceId = deviceId;
        this.nodeId = nodeId;
        this.mac = mac;
        this.firmwareVersion = firmwareVersion;
        this.mobilePub = mobilePub;
        this.devicePub = devicePub;
        this.mobileNonce = mobileNonce;
        this.deviceNonce = deviceNonce;
    }
}
