package com.oilij.lantvremote.crypto;

import java.security.PrivateKey;
import java.security.cert.X509Certificate;

/**
 * Contract for managing the client X.509 identity and pinned TV certificate fingerprints.
 */
public interface IdentityStore {

    X509Certificate getClientCertificate();

    PrivateKey getClientPrivateKey();

    void ensureClientIdentity(String commonName) throws Exception;

    String getTrustedFingerprint(String deviceId);

    void saveTrustedFingerprint(String deviceId, String sha256Fingerprint);

    void clearTrustedFingerprint(String deviceId);
}
