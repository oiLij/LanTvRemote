package com.oilij.lantvremote.crypto;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.Nullable;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.math.BigInteger;
import java.security.Key;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.util.Date;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Permanent PKCS12 RSA-2048 client identity store for Android TV Remote Protocol v2 mutual TLS.
 * Never registers BouncyCastleProvider globally so Conscrypt remains undisturbed.
 */
public final class Pkcs12IdentityStore implements IdentityStore {

    public static final String DEFAULT_COMMON_NAME = "LanTvRemote";
    private static final String KEYSTORE_FILE_NAME = "client_identity.p12";
    private static final String KEYSTORE_TYPE = "PKCS12";
    private static final String KEY_ALIAS = "lantvremote_client";
    private static final char[] INTERNAL_PASSPHRASE = "LanTvRemote_Internal_PKCS12_KeyStore_v1".toCharArray();
    private static final String PREFS_TRUSTED_CERTS = "lantvremote_trusted_certs";

    private static final int RSA_KEY_SIZE = 2048;
    private static final long CERT_VALIDITY_YEARS = 25L;

    private final File keystoreFile;
    private final SharedPreferences trustedPrefs;
    private final Object lock = new Object();

    @Nullable
    private KeyStore cachedKeyStore;
    @Nullable
    private X509Certificate cachedCertificate;
    @Nullable
    private PrivateKey cachedPrivateKey;
    @Nullable
    private RSAPublicKey cachedPublicKey;
    @Nullable
    private KeyManager[] cachedKeyManagers;

    /**
     * Custom X509TrustManager that captures the TV's certificate chain and computes its
     * colon-less lowercase SHA-256 fingerprint during the TLS handshake.
     */
    public static final class PeerCertCaptor implements X509TrustManager {
        @Nullable
        private volatile X509Certificate[] serverChain;
        @Nullable
        private volatile X509Certificate leafCert;
        @Nullable
        private volatile String fingerprint;

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) {
            // Client trust is not evaluated here.
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType)
                throws CertificateException {
            if (chain == null || chain.length == 0 || chain[0] == null) {
                throw new CertificateException("TV presented an empty certificate chain");
            }
            X509Certificate[] copy = chain.clone();
            X509Certificate leaf = copy[0];
            String sha256;
            try {
                sha256 = PairingCrypto.sha256Fingerprint(leaf);
            } catch (CertificateEncodingException e) {
                throw new CertificateException("Failed to compute TV certificate fingerprint", e);
            }
            this.serverChain = copy;
            this.leafCert = leaf;
            this.fingerprint = sha256;
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }

        @Nullable
        public X509Certificate[] getServerChain() {
            X509Certificate[] chain = serverChain;
            return chain == null ? null : chain.clone();
        }

        @Nullable
        public X509Certificate getLeafCert() {
            return leafCert;
        }

        @Nullable
        public RSAPublicKey getServerPublicKey() {
            X509Certificate cert = leafCert;
            if (cert != null && cert.getPublicKey() instanceof RSAPublicKey) {
                return (RSAPublicKey) cert.getPublicKey();
            }
            return null;
        }

        @Nullable
        public String getFingerprint() {
            return fingerprint;
        }
    }

    public Pkcs12IdentityStore(Context context) {
        Context appContext = Objects.requireNonNull(context, "context must not be null").getApplicationContext();
        this.keystoreFile = new File(appContext.getFilesDir(), KEYSTORE_FILE_NAME);
        this.trustedPrefs = appContext.getSharedPreferences(PREFS_TRUSTED_CERTS, Context.MODE_PRIVATE);
    }

    @Override
    @Nullable
    public X509Certificate getClientCertificate() {
        synchronized (lock) {
            return cachedCertificate;
        }
    }

    @Override
    @Nullable
    public PrivateKey getClientPrivateKey() {
        synchronized (lock) {
            return cachedPrivateKey;
        }
    }

    @Nullable
    public RSAPublicKey getClientRsaPublicKey() {
        synchronized (lock) {
            return cachedPublicKey;
        }
    }

    @Override
    public void ensureClientIdentity(String commonName) throws Exception {
        String cn = (commonName == null || commonName.trim().isEmpty())
                ? DEFAULT_COMMON_NAME
                : commonName.trim();
        synchronized (lock) {
            if (cachedKeyStore != null
                    && cachedCertificate != null
                    && cachedPrivateKey != null
                    && cachedPublicKey != null
                    && cachedKeyManagers != null) {
                return;
            }

            if (keystoreFile.exists() && keystoreFile.length() > 0) {
                loadFromDiskLocked();
                return;
            }

            generateAndPersistLocked(cn);
        }
    }

    /**
     * Builds a mutual-TLS SSLContext using the permanent client KeyManager and the given
     * PeerCertCaptor trust manager.
     */
    public SSLContext createSslContext(PeerCertCaptor trustManager) throws Exception {
        Objects.requireNonNull(trustManager, "trustManager must not be null");
        KeyManager[] managers;
        synchronized (lock) {
            if (cachedKeyManagers == null) {
                ensureClientIdentity(DEFAULT_COMMON_NAME);
            }
            managers = cachedKeyManagers;
        }
        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(managers, new TrustManager[]{trustManager}, new SecureRandom());
        return sslContext;
    }

    @Override
    @Nullable
    public String getTrustedFingerprint(String deviceId) {
        if (deviceId == null) {
            return null;
        }
        return trustedPrefs.getString(deviceId, null);
    }

    @Override
    public void saveTrustedFingerprint(String deviceId, String sha256Fingerprint) {
        if (deviceId == null || sha256Fingerprint == null) {
            return;
        }
        trustedPrefs.edit().putString(deviceId, sha256Fingerprint).apply();
    }

    @Override
    public void clearTrustedFingerprint(String deviceId) {
        if (deviceId == null) {
            return;
        }
        trustedPrefs.edit().remove(deviceId).apply();
    }

    private void loadFromDiskLocked() throws Exception {
        KeyStore keyStore = KeyStore.getInstance(KEYSTORE_TYPE);
        try (FileInputStream fis = new FileInputStream(keystoreFile)) {
            keyStore.load(fis, INTERNAL_PASSPHRASE);
        }
        Key key = keyStore.getKey(KEY_ALIAS, INTERNAL_PASSPHRASE);
        Certificate cert = keyStore.getCertificate(KEY_ALIAS);
        if (!(key instanceof PrivateKey) || !(cert instanceof X509Certificate)) {
            throw new IllegalStateException("PKCS12 keystore missing expected client key/cert");
        }
        PublicKey publicKey = cert.getPublicKey();
        if (!(publicKey instanceof RSAPublicKey)) {
            throw new IllegalStateException("Client certificate public key is not RSA");
        }

        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(keyStore, INTERNAL_PASSPHRASE);

        this.cachedKeyStore = keyStore;
        this.cachedPrivateKey = (PrivateKey) key;
        this.cachedCertificate = (X509Certificate) cert;
        this.cachedPublicKey = (RSAPublicKey) publicKey;
        this.cachedKeyManagers = kmf.getKeyManagers();
    }

    private void generateAndPersistLocked(String commonName) throws Exception {
        // Use default JCA (never register BouncyCastle globally)
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(RSA_KEY_SIZE, new SecureRandom());
        KeyPair keyPair = kpg.generateKeyPair();

        long now = System.currentTimeMillis();
        Date notBefore = new Date(now - TimeUnit.DAYS.toMillis(1));
        Date notAfter = new Date(now + TimeUnit.DAYS.toMillis(365L * CERT_VALIDITY_YEARS));
        BigInteger serial = new BigInteger(63, new SecureRandom()).add(BigInteger.ONE);

        X500Name dn = new X500Name("CN=" + commonName);
        JcaX509v3CertificateBuilder certBuilder = new JcaX509v3CertificateBuilder(
                dn,
                serial,
                notBefore,
                notAfter,
                dn,
                keyPair.getPublic()
        );

        ContentSigner signer = new JcaContentSignerBuilder("SHA256withRSA")
                .build(keyPair.getPrivate());
        X509CertificateHolder holder = certBuilder.build(signer);

        // Local provider instance only for X.509 conversion; never added to Security providers.
        BouncyCastleProvider localBcProvider = new BouncyCastleProvider();
        X509Certificate cert = new JcaX509CertificateConverter()
                .setProvider(localBcProvider)
                .getCertificate(holder);
        cert.checkValidity(new Date(now));

        KeyStore keyStore = KeyStore.getInstance(KEYSTORE_TYPE);
        keyStore.load(null, null);
        keyStore.setKeyEntry(
                KEY_ALIAS,
                keyPair.getPrivate(),
                INTERNAL_PASSPHRASE,
                new Certificate[]{cert}
        );

        File parent = keystoreFile.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }

        File tempFile = new File(parent, KEYSTORE_FILE_NAME + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tempFile)) {
            keyStore.store(fos, INTERNAL_PASSPHRASE);
            fos.getFD().sync();
        }
        if (keystoreFile.exists() && !keystoreFile.delete()) {
            throw new IllegalStateException("Unable to replace existing PKCS12 keystore");
        }
        if (!tempFile.renameTo(keystoreFile)) {
            throw new IllegalStateException("Unable to persist PKCS12 keystore");
        }

        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(keyStore, INTERNAL_PASSPHRASE);

        this.cachedKeyStore = keyStore;
        this.cachedPrivateKey = keyPair.getPrivate();
        this.cachedCertificate = cert;
        this.cachedPublicKey = (RSAPublicKey) keyPair.getPublic();
        this.cachedKeyManagers = kmf.getKeyManagers();
    }
}
