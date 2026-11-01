package musegadget.service;

/** An image attachment for {@link LocalSocket#sendLocalMessage}. */
public final class LocalImage {
    public final String mimeType;
    public final byte[] data;
    public final String filename;

    public LocalImage(String mimeType, byte[] data, String filename) {
        this.mimeType = mimeType;
        this.data = data;
        this.filename = filename;
    }
}
