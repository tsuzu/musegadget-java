package musegadget.ble;

/**
 * The provisioning fields of a provision_v2 command. The Wi-Fi fields of
 * the command are deliberately dropped, as in the reference: this device
 * only sets up when it is already online. Mirrors Go's ble.Credentials.
 */
public final class Credentials {
    public final String accessToken;
    public final String refreshToken;
    public final String username;
    public final String apiUrl;
    public final String apiUrlV2;
    public final String noiseHost;

    public Credentials(String accessToken, String refreshToken, String username,
            String apiUrl, String apiUrlV2, String noiseHost) {
        this.accessToken = accessToken;
        this.refreshToken = refreshToken;
        this.username = username;
        this.apiUrl = apiUrl;
        this.apiUrlV2 = apiUrlV2;
        this.noiseHost = noiseHost;
    }
}
