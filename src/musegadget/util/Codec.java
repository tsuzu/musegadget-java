package musegadget.util;

import java.util.Base64;

import musegadget.MuseGadgetException;

/** Hex and base64url helpers shared by the pairing, BLE and API code. */
public final class Codec {
    private Codec() {
    }

    public static byte[] hexDecode(String hex) {
        if ((hex.length() & 1) != 0) {
            throw new MuseGadgetException("odd-length hex string");
        }
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(hex.charAt(2 * i), 16);
            int lo = Character.digit(hex.charAt(2 * i + 1), 16);
            if (hi < 0 || lo < 0) {
                throw new MuseGadgetException("invalid hex string");
            }
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    public static String hexEncode(byte[] data) {
        char[] digits = "0123456789abcdef".toCharArray();
        char[] out = new char[data.length * 2];
        for (int i = 0; i < data.length; i++) {
            out[2 * i] = digits[(data[i] >> 4) & 0xF];
            out[2 * i + 1] = digits[data[i] & 0xF];
        }
        return new String(out);
    }

    /** Base64url without padding, as used by the pairing protocol. */
    public static String b64urlEncode(byte[] data) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(data);
    }

    public static byte[] b64urlDecode(String text) {
        return Base64.getUrlDecoder().decode(text);
    }
}
