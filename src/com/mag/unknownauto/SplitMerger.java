package com.mag.unknownauto;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import com.android.apksig.ApkSigner;
import com.reandroid.apk.ApkBundle;
import com.reandroid.apk.ApkModule;
import com.reandroid.archive.InputSource;
import com.reandroid.archive.ZipEntryMap;

import java.io.File;
import java.io.IOException;
import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipFile;

import javax.security.auth.x500.X500Principal;

/**
 * Pure-Java offline XAPK split merger and APK signer backed by ARSCLib and apksig.
 * Combines a base APK and its split config APKs into one standalone APK signed with a
 * device-local key so non-root phones can install it via the system package installer
 * with Google Play attribution.
 */
final class SplitMerger {

    private static final String KEYSTORE_PROVIDER = "AndroidKeyStore";
    private static final String KEY_ALIAS = "unknownauto_merge";

    private SplitMerger() {
    }

    static final class SignerKey {
        final PrivateKey privateKey;
        final X509Certificate certificate;

        SignerKey(PrivateKey privateKey, X509Certificate certificate) {
            if (privateKey == null || certificate == null) {
                throw new IllegalArgumentException("SignerKey requires non-null key and certificate");
            }
            this.privateKey = privateKey;
            this.certificate = certificate;
        }
    }

    /** Returns true when a split XAPK should offer the merge-to-single-APK path. */
    static boolean shouldOfferMerge(int apkCount, boolean hasRoot) {
        return apkCount > 1 && !hasRoot;
    }

    /**
     * Validates that {@code apks} holds at least a base APK and one split APK, every entry is
     * a distinct non-empty ZIP file, and the first APK contains {@code AndroidManifest.xml}.
     */
    static boolean hasRequiredBase(List<File> apks) throws IOException {
        if (apks == null || apks.size() < 2) {
            throw new IOException("Expected at least 2 APKs (base + split) to merge");
        }
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < apks.size(); i++) {
            File f = apks.get(i);
            if (f == null || !f.isFile() || f.length() == 0) {
                throw new IOException("Missing or empty APK at index " + i + ": " + f);
            }
            String canonical = f.getCanonicalPath();
            if (!seen.add(canonical)) {
                throw new IOException("Duplicate APK in split bundle: " + f.getName());
            }
            try (ZipFile zf = new ZipFile(f)) {
                if (i == 0 && zf.getEntry("AndroidManifest.xml") == null) {
                    throw new IOException("Base APK is missing AndroidManifest.xml: " + f.getName());
                }
            } catch (IOException e) {
                throw new IOException("Invalid or corrupt APK (" + f.getName() + "): " + e.getMessage(), e);
            }
        }
        return true;
    }

    /** Loads the persistent device-local signing key from AndroidKeyStore, creating it once if absent. */
    static SignerKey loadOrCreateDeviceKey() throws Exception {
        KeyStore ks = KeyStore.getInstance(KEYSTORE_PROVIDER);
        ks.load(null);
        if (ks.containsAlias(KEY_ALIAS)) {
            PrivateKey existingKey = (PrivateKey) ks.getKey(KEY_ALIAS, null);
            Certificate existingCert = ks.getCertificate(KEY_ALIAS);
            if (existingKey != null && existingCert instanceof X509Certificate) {
                return new SignerKey(existingKey, (X509Certificate) existingCert);
            }
            ks.deleteEntry(KEY_ALIAS);
        }
        KeyPairGenerator kpg = KeyPairGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_RSA, KEYSTORE_PROVIDER);
        long now = System.currentTimeMillis();
        KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(
                KEY_ALIAS, KeyProperties.PURPOSE_SIGN)
                .setKeySize(2048)
                .setDigests(KeyProperties.DIGEST_SHA256,
                        KeyProperties.DIGEST_SHA512,
                        KeyProperties.DIGEST_SHA1)
                .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
                .setCertificateSubject(new X500Principal("CN=UnknownAuto Local Merge"))
                .setCertificateSerialNumber(BigInteger.valueOf(Math.max(1L, now)))
                .setCertificateNotBefore(new Date(0L))
                .setCertificateNotAfter(new Date(now + 1000L * 86400L * 365L * 25L))
                .build();
        kpg.initialize(spec);
        KeyPair kp = kpg.generateKeyPair();
        X509Certificate cert = (X509Certificate) ks.getCertificate(KEY_ALIAS);
        if (cert == null) {
            throw new IllegalStateException("AndroidKeyStore did not retain generated certificate");
        }
        return new SignerKey(kp.getPrivate(), cert);
    }

    /**
     * Merges {@code apks} (base first, then splits) into a single APK and signs it with v1/v2/v3
     * signatures into {@code outApk}.
     */
    static void mergeToSingleApk(List<File> apks, File outApk, SignerKey key, int minSdk)
            throws Exception {
        hasRequiredBase(apks);
        if (outApk == null) {
            throw new IOException("Output APK file is null");
        }
        if (key == null) {
            throw new IllegalArgumentException("SignerKey is null");
        }
        File parent = outApk.getAbsoluteFile().getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("Cannot create output directory: " + parent);
        }
        File unsignedTmp = File.createTempFile("ua-merged-", ".apk", parent);
        try {
            ApkModule merged = null;
            try (ApkBundle bundle = new ApkBundle()) {
                for (int i = 0; i < apks.size(); i++) {
                    File f = apks.get(i);
                    String modName = i == 0 ? "base" : ("split_" + i + "_" + f.getName());
                    ApkModule mod = ApkModule.loadApkFile(f, modName);
                    bundle.addModule(mod);
                }
                merged = bundle.mergeModules(true);
                merged.setApkSignatureBlock(null);
                stripSignatureFiles(merged.getZipEntryMap());
                merged.writeApk(unsignedTmp);
            } finally {
                if (merged != null) {
                    try {
                        merged.close();
                    } catch (IOException ignore) {
                        // best effort
                    }
                }
            }

            ApkSigner.SignerConfig cfg = new ApkSigner.SignerConfig.Builder(
                    "unknownauto",
                    key.privateKey,
                    Collections.singletonList(key.certificate))
                    .build();
            ApkSigner signer = new ApkSigner.Builder(Collections.singletonList(cfg))
                    .setInputApk(unsignedTmp)
                    .setOutputApk(outApk)
                    .setV1SigningEnabled(true)
                    .setV2SigningEnabled(true)
                    .setV3SigningEnabled(true)
                    .setMinSdkVersion(Math.max(21, minSdk))
                    .setLibraryPageAlignmentBytes(4096)
                    .build();
            signer.sign();
        } finally {
            unsignedTmp.delete();
        }
    }

    private static void stripSignatureFiles(ZipEntryMap entries) {
        if (entries == null) {
            return;
        }
        entries.removeIf(src -> isSignatureEntry(entryPath(src)));
    }

    private static String entryPath(InputSource src) {
        if (src == null) {
            return "";
        }
        String p = src.getAlias();
        return p != null ? p : (src.getName() != null ? src.getName() : "");
    }

    private static boolean isSignatureEntry(String rawPath) {
        if (rawPath == null) {
            return false;
        }
        String p = rawPath.replace('\\', '/');
        while (p.startsWith("/")) {
            p = p.substring(1);
        }
        String upper = p.toUpperCase(Locale.US);
        if (!upper.startsWith("META-INF/")) {
            return false;
        }
        String name = upper.substring("META-INF/".length());
        if (name.contains("/")) {
            return false;
        }
        return name.equals("MANIFEST.MF")
                || name.endsWith(".SF")
                || name.endsWith(".RSA")
                || name.endsWith(".DSA")
                || name.endsWith(".EC")
                || name.endsWith(".MF");
    }
}
