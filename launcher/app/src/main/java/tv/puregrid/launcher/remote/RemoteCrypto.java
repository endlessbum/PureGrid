package tv.puregrid.launcher.remote;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;

/**
 * Random tokens and one-way hashes for the remote: the pairing tokens, the per-phone secrets
 * and the hashes the TV keeps instead of the secrets themselves. Pure Java, no Android calls.
 */
final class RemoteCrypto {
    private RemoteCrypto() {}

    /** Lower-case hex of {@code bytes} random bytes. */
    static String randomHex(SecureRandom random, int bytes) {
        byte[] buf = new byte[bytes];
        random.nextBytes(buf);
        return hex(buf);
    }

    static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            out.append(Character.forDigit((b >> 4) & 0xF, 16));
            out.append(Character.forDigit(b & 0xF, 16));
        }
        return out.toString();
    }

    /** SHA-256 of {@code salt + ":" + value} as hex; the salt makes two TVs hash differently. */
    static String hash(String salt, String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return hex(md.digest((salt + ":" + value).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 missing", e);
        }
    }

    /** Constant-time comparison, so a wrong guess takes as long as a right one. */
    static boolean equalsConstant(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    /** True for a string made only of lower-case hex digits. */
    static boolean isHex(String s, int minLength, int maxLength) {
        if (s == null || s.length() < minLength || s.length() > maxLength) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
        }
        return true;
    }
}
