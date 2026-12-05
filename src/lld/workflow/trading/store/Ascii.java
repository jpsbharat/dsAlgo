package lld.workflow.trading.store;

import java.nio.ByteBuffer;

/**
 * Reads and writes short ASCII strings in a fixed-size field: one length byte followed by
 * {@code maxLength} bytes. Uses absolute get/put only, so the buffer position never changes.
 */
final class Ascii {

    private Ascii() {
    }

    /** Bytes a field of {@code maxLength} chars takes: length byte plus the chars. */
    static int fieldSize(int maxLength) {
        return 1 + maxLength;
    }

    static void put(ByteBuffer buf, int offset, String s, int maxLength) {
        if (s == null) {
            buf.put(offset, (byte) 0);
            return;
        }
        if (s.length() > maxLength) {
            throw new IllegalArgumentException("'" + s + "' is longer than " + maxLength + " chars");
        }
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) > 0x7F) {
                throw new IllegalArgumentException("'" + s + "' is not ASCII");
            }
        }
        // Validated first, so a bad string never leaves a half-written field.
        buf.put(offset, (byte) s.length());
        for (int i = 0; i < s.length(); i++) {
            buf.put(offset + 1 + i, (byte) s.charAt(i));
        }
    }

    /** Like {@link #put} but cuts {@code s} to {@code maxLength} chars and replaces non-ASCII chars with '?'. */
    static void putTruncated(ByteBuffer buf, int offset, String s, int maxLength) {
        if (s == null) {
            put(buf, offset, null, maxLength);
            return;
        }
        StringBuilder sb = new StringBuilder(Math.min(s.length(), maxLength));
        for (int i = 0; i < s.length() && sb.length() < maxLength; i++) {
            char c = s.charAt(i);
            sb.append(c <= 0x7F ? c : '?');
        }
        put(buf, offset, sb.toString(), maxLength);
    }

    /** Returns the stored string, or {@code null} if the field is empty. */
    static String get(ByteBuffer buf, int offset) {
        int length = buf.get(offset);
        if (length == 0) {
            return null;
        }
        byte[] bytes = new byte[length];
        buf.get(offset + 1, bytes);
        return new String(bytes, java.nio.charset.StandardCharsets.US_ASCII);
    }

    static boolean isEmpty(ByteBuffer buf, int offset) {
        return buf.get(offset) == 0;
    }

    /** Allocation-free comparison of the stored string with {@code s}. */
    static boolean equalsString(ByteBuffer buf, int offset, String s) {
        int length = buf.get(offset);
        if (length != s.length()) {
            return false;
        }
        for (int i = 0; i < length; i++) {
            if (buf.get(offset + 1 + i) != (byte) s.charAt(i)) {
                return false;
            }
        }
        return true;
    }
}
