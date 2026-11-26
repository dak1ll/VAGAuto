package com.mag.unknownauto;

import com.android.apksig.ApkVerifier;
import com.reandroid.apk.ApkModule;
import com.reandroid.archive.ByteInputSource;
import com.reandroid.arsc.chunk.xml.AndroidManifestBlock;
import com.reandroid.arsc.chunk.xml.ResXmlElement;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class SplitMergerTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void offersMergeOnlyWhenSplitPresentAndNoRoot() {
        assertTrue(SplitMerger.shouldOfferMerge(2, false));
        assertTrue(SplitMerger.shouldOfferMerge(4, false));
        assertFalse(SplitMerger.shouldOfferMerge(1, false));
        assertFalse(SplitMerger.shouldOfferMerge(0, false));
        assertFalse(SplitMerger.shouldOfferMerge(2, true));
    }

    @Test
    public void rejectsInvalidOrMissingBaseBundles() throws Exception {
        SplitMerger.SignerKey key = createTestKey();
        File out = tmp.newFile("out.apk");

        try {
            SplitMerger.hasRequiredBase(null);
            fail("expected IOException for null list");
        } catch (IOException expected) {
        }

        try {
            SplitMerger.hasRequiredBase(Collections.<File>emptyList());
            fail("expected IOException for empty list");
        } catch (IOException expected) {
        }

        File single = tmp.newFile("single.apk");
        writeZip(single, "AndroidManifest.xml", new byte[]{1, 2, 3});
        try {
            SplitMerger.hasRequiredBase(Collections.singletonList(single));
            fail("expected IOException for single APK");
        } catch (IOException expected) {
        }

        File missing = new File(tmp.getRoot(), "does-not-exist.apk");
        try {
            SplitMerger.hasRequiredBase(Arrays.asList(single, missing));
            fail("expected IOException for missing split");
        } catch (IOException expected) {
        }

        File sameAlias = new File(tmp.getRoot(), "./single.apk");
        try {
            SplitMerger.hasRequiredBase(Arrays.asList(single, sameAlias));
            fail("expected IOException for duplicate canonical APK paths");
        } catch (IOException expected) {
        }

        File emptyApk = tmp.newFile("empty.apk");
        try {
            SplitMerger.hasRequiredBase(Arrays.asList(single, emptyApk));
            fail("expected IOException for 0-byte APK");
        } catch (IOException expected) {
        }

        File corruptZip = tmp.newFile("corrupt.apk");
        try (FileOutputStream fos = new FileOutputStream(corruptZip)) {
            fos.write("not-a-valid-zip-file".getBytes(StandardCharsets.UTF_8));
        }
        try {
            SplitMerger.hasRequiredBase(Arrays.asList(single, corruptZip));
            fail("expected IOException for corrupt ZIP APK");
        } catch (IOException expected) {
        }
        try {
            SplitMerger.mergeToSingleApk(Arrays.asList(single, corruptZip), out, key, 26);
            fail("expected IOException for corrupt ZIP input in mergeToSingleApk");
        } catch (IOException expected) {
        }

        File noManifestBase = tmp.newFile("not-a-base.apk");
        writeZip(noManifestBase, "classes.dex", new byte[]{1, 2, 3});
        File split = tmp.newFile("split.apk");
        writeZip(split, "lib/arm64-v8a/liba.so", new byte[]{4, 5});
        try {
            SplitMerger.mergeToSingleApk(Arrays.asList(noManifestBase, split), out, key, 26);
            fail("expected IOException for missing AndroidManifest.xml in base");
        } catch (IOException expected) {
        }
    }

    @Test
    public void mergesAndSignsSplitBundleWithV2Verification() throws Exception {
        File baseSrc = findBaseApk();
        File base = new File(tmp.getRoot(), "base.apk");
        copyFile(baseSrc, base);

        int versionCode;
        String pkg;
        try (ApkModule baseMod = ApkModule.loadApkFile(base)) {
            AndroidManifestBlock mf = baseMod.getAndroidManifestBlock();
            assertNotNull(mf);
            pkg = mf.getPackageName();
            Integer vc = mf.getVersionCode();
            versionCode = vc != null ? vc : 1;
        }

        File split = new File(tmp.getRoot(), "config.arm64_v8a.apk");
        AndroidManifestBlock splitMf = AndroidManifestBlock.empty();
        splitMf.setPackageName(pkg);
        splitMf.setVersionCode(versionCode);
        splitMf.setSplit("config.arm64_v8a", true);
        try (ApkModule splitMod = new ApkModule()) {
            splitMod.setManifest(splitMf);
            splitMod.add(new ByteInputSource(new byte[]{0x7f, 'E', 'L', 'F'}, "lib/arm64-v8a/libdummy.so"));
            splitMod.add(new ByteInputSource("stale-sf".getBytes(StandardCharsets.UTF_8), "META-INF/OLD.SF"));
            splitMod.writeApk(split);
        }

        SplitMerger.SignerKey key = createTestKey();
        File merged = new File(tmp.getRoot(), "merged.apk");
        SplitMerger.mergeToSingleApk(Arrays.asList(base, split), merged, key, 26);

        assertTrue("merged apk missing", merged.isFile() && merged.length() > 0);

        ApkVerifier.Result vres = new ApkVerifier.Builder(merged).build().verify();
        assertTrue("ApkVerifier failed: " + vres.getErrors(), vres.isVerified());
        assertTrue("APK v1 or v2 scheme not verified",
                vres.isVerifiedUsingV1Scheme() || vres.isVerifiedUsingV2Scheme());
        assertTrue("APK v2 scheme not verified", vres.isVerifiedUsingV2Scheme());
        assertTrue("APK v3 scheme not verified", vres.isVerifiedUsingV3Scheme());

        try (ApkModule mergedMod = ApkModule.loadApkFile(merged)) {
            AndroidManifestBlock mergedMf = mergedMod.getAndroidManifest();
            assertNotNull("merged manifest missing", mergedMf);
            assertFalse("merged APK must not be marked as split", mergedMf.isSplit());
            assertNull("merged APK must not have split name", mergedMf.getSplit());
            ResXmlElement appEl = mergedMf.getApplicationElement();
            if (appEl != null) {
                assertNull("merged APK must not have isSplitRequired",
                        appEl.searchAttributeByName("isSplitRequired"));
            }
        }

        Set<String> entries = new HashSet<>();
        try (ZipFile zf = new ZipFile(merged)) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                entries.add(en.nextElement().getName());
            }
        }
        assertTrue("missing AndroidManifest.xml", entries.contains("AndroidManifest.xml"));
        assertTrue("missing split native lib", entries.contains("lib/arm64-v8a/libdummy.so"));
        assertFalse("stale META-INF/OLD.SF must be stripped", entries.contains("META-INF/OLD.SF"));
    }

    private static File findBaseApk() {
        File built = new File("unknownauto.apk");
        if (built.isFile()) {
            return built;
        }
        File base = new File("build/base.apk");
        if (base.isFile()) {
            return base;
        }
        throw new IllegalStateException("Run build-win.py unknownauto first so base APK exists");
    }

    private SplitMerger.SignerKey createTestKey() throws Exception {
        File p12 = new File(tmp.getRoot(), "test.p12");
        String keytool = System.getProperty("java.home") + File.separator + "bin" + File.separator + "keytool";
        Process p = new ProcessBuilder(
                keytool, "-genkeypair",
                "-storetype", "PKCS12",
                "-keystore", p12.getAbsolutePath(),
                "-storepass", "testpass",
                "-keypass", "testpass",
                "-alias", "testkey",
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-validity", "365",
                "-dname", "CN=UnknownAutoTest"
        ).redirectErrorStream(true).start();
        int rc = p.waitFor();
        if (rc != 0) {
            throw new IllegalStateException("keytool failed with exit code " + rc);
        }
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (FileInputStream in = new FileInputStream(p12)) {
            ks.load(in, "testpass".toCharArray());
        }
        PrivateKey pk = (PrivateKey) ks.getKey("testkey", "testpass".toCharArray());
        X509Certificate cert = (X509Certificate) ks.getCertificate("testkey");
        return new SplitMerger.SignerKey(pk, cert);
    }

    private static void writeZip(File out, String entryName, byte[] data) throws IOException {
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(out))) {
            zos.putNextEntry(new ZipEntry(entryName));
            zos.write(data);
            zos.closeEntry();
        }
    }

    private static void copyFile(File src, File dst) throws IOException {
        try (FileInputStream in = new FileInputStream(src);
             FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
        }
    }
}
