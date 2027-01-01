package com.oilij.lantvremote.crypto;

import java.math.BigInteger;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Cryptographic helpers for Android TV Remote Protocol v2 pairing and certificate pinning.
 */
public final class PairingCrypto {

    private static final Pattern HEX_PIN_PATTERN = Pattern.compile("^[0-9A-Fa-f]{6}$");
    private static final char[] HEX_CHARS = "0123456789abcdef".toCharArray();

    private PairingCrypto() {
    }

    /**
     * Result of computing the Polo/Protocol v2 pairing secret digest.
     */
    public static final class PairingHashResult {
        private final byte[] digest;
        private final boolean matchesFirstByte;

        public PairingHashResult(byte[] digest, boolean matchesFirstByte) {
            this.digest = Arrays.copyOf(Objects.requireNonNull(digest, "digest must not be null"), digest.length);
            this.matchesFirstByte = matchesFirstByte;
        }

        public byte[] getDigest() {
            return Arrays.copyOf(digest, digest.length);
        }

        public boolean matchesFirstByte() {
            return matchesFirstByte;
        }
    }

    /**
     * Returns unsigned big-endian bytes for a BigInteger, stripping a single leading 0x00 sign byte
     * when present.
     */
    public static byte[] stripLeadingZero(BigInteger value) {
        if (value == null) {
            throw new IllegalArgumentException("BigInteger value must not be null");
        }
        byte[] bytes = value.toByteArray();
        if (bytes.length > 1 && bytes[0] == 0x00) {
            return Arrays.copyOfRange(bytes, 1, bytes.length);
        }
        return bytes;
    }

    /**
     * Computes the lowercase, colon-less SHA-256 fingerprint of an X.509 certificate.
     */
    public static String sha256Fingerprint(X509Certificate cert) throws CertificateEncodingException {
        if (cert == null) {
            throw new IllegalArgumentException("Certificate must not be null");
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(cert.getEncoded());
            return bytesToHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", e);
        }
    }

    /**
     * Validates a 6-character hex PIN and computes the Protocol v2 pairing secret digest.
     */
    public static PairingHashResult computePairingDigest(
            RSAPublicKey clientKey,
            RSAPublicKey serverKey,
            String sixCharHexPin
    ) {
        Objects.requireNonNull(clientKey, "clientKey must not be null");
        Objects.requireNonNull(serverKey, "serverKey must not be null");
        if (sixCharHexPin == null || !HEX_PIN_PATTERN.matcher(sixCharHexPin).matches()) {
            throw new IllegalArgumentException("PIN must be exactly 6 hexadecimal characters");
        }

        byte[] pinBytes = decodeHex(sixCharHexPin);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(stripLeadingZero(clientKey.getModulus()));
            md.update(stripLeadingZero(clientKey.getPublicExponent()));
            md.update(stripLeadingZero(serverKey.getModulus()));
            md.update(stripLeadingZero(serverKey.getPublicExponent()));
            md.update(pinBytes[1]);
            md.update(pinBytes[2]);
            byte[] digest = md.digest();
            boolean matchesFirstByte = digest.length > 0 && digest[0] == pinBytes[0];
            return new PairingHashResult(digest, matchesFirstByte);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", e);
        }
    }

    public static boolean isValidSixCharHexPin(String pin) {
        return pin != null && HEX_PIN_PATTERN.matcher(pin).matches();
    }

    public static String normalizeHexPin(String pin) {
        return pin == null ? "" : pin.trim().toUpperCase(Locale.ROOT);
    }

    private static byte[] decodeHex(String hex) {
        int len = hex.length();
        byte[] out = new byte[len / 2];
        for (int i = 0; i < len; i += 2) {
            int high = Character.digit(hex.charAt(i), 16);
            int low = Character.digit(hex.charAt(i + 1), 16);
            out[i / 2] = (byte) ((high << 4) + low);
        }
        return out;
    }

    public static String bytesToHex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = HEX_CHARS[v >>> 4];
            out[i * 2 + 1] = HEX_CHARS[v & 0x0F];
        }
        return new String(out);
    }
}
