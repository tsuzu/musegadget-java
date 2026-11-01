package musegadget.service;

import java.time.Duration;

/**
 * The reconnect delay state: 2s doubling to a 60s ceiling, with a floor
 * (for token-level failures). Port of Go service.Backoff.
 */
public final class Backoff {
    public int failures;
    public double floor;

    /** Returns the next delay and counts the failure. */
    public Duration nextDelay() {
        // The delay saturates at the max after a handful of failures, so
        // cap the exponent: 2**failures stops being useful past that.
        int exponent = Math.min(failures, 16);
        double delay = Math.min(Service.BACKOFF_BASE_S * Math.pow(2, exponent), Service.BACKOFF_MAX_S);
        failures++;
        if (delay < floor) {
            delay = floor;
        }
        return Duration.ofMillis((long) (delay * 1000));
    }

    /** Clears the backoff after a healthy session. */
    public void reset() {
        failures = 0;
        floor = 0;
    }
}
