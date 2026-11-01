package musegadget.ble;

import java.util.Map;

/** Reports connectivity for the setup flow (Go: ble.Network). */
public interface Network {
    boolean isOnline();

    Map<String, Object> currentConnectionEntry();
}
