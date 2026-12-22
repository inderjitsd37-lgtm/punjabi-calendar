package com.punjabicalendar.app;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Intent;
import android.content.pm.ApplicationInfo;
import com.android.apksig.ApkSigner;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Focused security regression unit tests for PC-SEC-01 (Android APK Updater Security):
 * cryptographic signature verification via apksig ApkVerifier, signer SHA-256 fingerprint matching
 * (API 21-27 & API 28+), tampered APK rejection, wrong package rejection, downgrade rejection,
 * file replacement / SHA-256 pin enforcement, retry & onResume background revalidation, concurrency
 * serialization, and PackageInstaller confirmation intent validation.
 */
public class ApkUpdaterSecurityTest {
    private static final String APP_PKG = "com.punjabicalendar.app";
    private static final long INSTALLED_VC = 19L;
    private static final long MAX_BYTES = 50L * 1024L * 1024L;

    private static TestKeyAndCert legitimateSignerA;
    private static TestKeyAndCert attackerSignerB;

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    private static final class TestKeyAndCert {
        final KeyPair keyPair;
        final X509Certificate certificate;
        final byte[] encodedCert;

        TestKeyAndCert(KeyPair keyPair, X509Certificate certificate) throws Exception {
            this.keyPair = keyPair;
            this.certificate = certificate;
            this.encodedCert = certificate.getEncoded();
        }
    }

    @BeforeClass
    public static void setUpClass() throws Exception {
        legitimateSignerA = generateEphemeralEcSigner("CN=PunjabiCalendar Test Signer A");
        attackerSignerB = generateEphemeralEcSigner("CN=Untrusted Signer B");
    }

    @Test
    public void validNewerSameSignerApkPassesOnApi21AndApi34() throws Exception {
        File apk = buildSignedTestApk("valid-v20.apk", "v20-payload", Collections.singletonList(legitimateSignerA));
        FakeInspector inspectorApi21 = new FakeInspector(
                APP_PKG,
                INSTALLED_VC,
                ApkUpdateValidator.extractInstalledSignerBytesLegacy(new byte[][]{legitimateSignerA.encodedCert}));
        inspectorApi21.putArchive(apk, APP_PKG, 20L);

        assertNull(ApkUpdateValidator.verifyApkArchive(apk, 21, MAX_BYTES, inspectorApi21));

        FakeInspector inspectorApi34 = new FakeInspector(
                APP_PKG,
                INSTALLED_VC,
                ApkUpdateValidator.extractInstalledSignerBytesApi28(false, new byte[][]{legitimateSignerA.encodedCert}));
        inspectorApi34.putArchive(apk, APP_PKG, 20L);

        assertNull(ApkUpdateValidator.verifyApkArchive(apk, 34, MAX_BYTES, inspectorApi34));
    }

    @Test
    public void signerMismatchIsRejected() throws Exception {
        File attackerApk = buildSignedTestApk("attacker.apk", "evil-payload", Collections.singletonList(attackerSignerB));
        FakeInspector inspector = defaultSingleSignerInspector();
        inspector.putArchive(attackerApk, APP_PKG, 20L);

        assertEquals(
                ApkUpdateValidator.STATUS_BAD_APK,
                ApkUpdateValidator.verifyApkArchive(attackerApk, 28, MAX_BYTES, inspector));
    }

    @Test
    public void unexpectedExtraSignerOrInvalidMultiSignerSetIsRejected() throws Exception {
        File dualSignedApk = buildSignedTestApk(
                "dual-signer.apk",
                "dual-payload",
                Arrays.asList(legitimateSignerA, attackerSignerB));
        FakeInspector singleSignerInstalled = defaultSingleSignerInspector();
        singleSignerInstalled.putArchive(dualSignedApk, APP_PKG, 20L);

        // Single-signer installed app must reject an APK co-signed with an unexpected extra key
        assertEquals(
                ApkUpdateValidator.STATUS_BAD_APK,
                ApkUpdateValidator.verifyApkArchive(dualSignedApk, 30, MAX_BYTES, singleSignerInstalled));

        // Multi-signer installed app must accept exact matching signer set, and reject partial signer set
        List<byte[]> multiInstalled = ApkUpdateValidator.extractInstalledSignerBytesApi28(
                true,
                new byte[][]{legitimateSignerA.encodedCert, attackerSignerB.encodedCert});
        assertNotNull(multiInstalled);
        FakeInspector multiSignerInspector = new FakeInspector(APP_PKG, INSTALLED_VC, multiInstalled);
        multiSignerInspector.putArchive(dualSignedApk, APP_PKG, 20L);
        assertNull(ApkUpdateValidator.verifyApkArchive(dualSignedApk, 30, MAX_BYTES, multiSignerInspector));

        File singleSignedApk = buildSignedTestApk("single.apk", "single-payload", Collections.singletonList(legitimateSignerA));
        multiSignerInspector.putArchive(singleSignedApk, APP_PKG, 20L);
        assertEquals(
                ApkUpdateValidator.STATUS_BAD_APK,
                ApkUpdateValidator.verifyApkArchive(singleSignedApk, 30, MAX_BYTES, multiSignerInspector));

        // API 28+ invariant checks
        assertNull(ApkUpdateValidator.extractInstalledSignerBytesApi28(false,
                new byte[][]{legitimateSignerA.encodedCert, attackerSignerB.encodedCert}));
        assertNull(ApkUpdateValidator.extractInstalledSignerBytesApi28(true,
                new byte[][]{legitimateSignerA.encodedCert}));
        assertNull(ApkUpdateValidator.extractInstalledSignerBytesLegacy(new byte[0][]));
    }

    @Test
    public void tamperedOrUnsignedApkIsRejectedByApkVerifier() throws Exception {
        // 1. Unsigned archive carrying valid manifest/payload
        File unsignedApk = buildUnsignedZip("unsigned.apk", "web-index-v20");
        FakeInspector inspector = defaultSingleSignerInspector();
        inspector.putArchive(unsignedApk, APP_PKG, 20L);
        assertEquals(
                ApkUpdateValidator.STATUS_BAD_APK,
                ApkUpdateValidator.verifyApkArchive(unsignedApk, 24, MAX_BYTES, inspector));

        // 2. Signed with legitimate key, then 1 byte inside assets/www/index.html is modified on disk
        File tamperedApk = buildSignedTestApk("tampered.apk", "SAFE_WEB_CONTENT_MARKER_12345", Collections.singletonList(legitimateSignerA));
        byte[] raw = Files.readAllBytes(tamperedApk.toPath());
        byte[] needle = "SAFE_WEB_CONTENT".getBytes(StandardCharsets.UTF_8);
        int idx = indexOf(raw, needle);
        assertTrue("Expected payload marker in uncompressed ZIP entry", idx >= 0);
        raw[idx] = (byte) (raw[idx] ^ 0x01);
        Files.write(tamperedApk.toPath(), raw);

        inspector.putArchive(tamperedApk, APP_PKG, 20L);
        assertEquals(
                ApkUpdateValidator.STATUS_BAD_APK,
                ApkUpdateValidator.verifyApkArchive(tamperedApk, 21, MAX_BYTES, inspector));
        assertEquals(
                ApkUpdateValidator.STATUS_BAD_APK,
                ApkUpdateValidator.verifyApkArchive(tamperedApk, 34, MAX_BYTES, inspector));
    }

    @Test
    public void wrongPackageNameAndVersionDowngradeAreRejected() throws Exception {
        File validSigned = buildSignedTestApk("pkg-check.apk", "payload", Collections.singletonList(legitimateSignerA));

        FakeInspector wrongPkgInspector = defaultSingleSignerInspector();
        wrongPkgInspector.putArchive(validSigned, "com.other.malicious.app", 99L);
        assertEquals(
                ApkUpdateValidator.STATUS_BAD_APK,
                ApkUpdateValidator.verifyApkArchive(validSigned, 29, MAX_BYTES, wrongPkgInspector));

        FakeInspector sameVerInspector = defaultSingleSignerInspector();
        sameVerInspector.putArchive(validSigned, APP_PKG, INSTALLED_VC);
        assertEquals(
                ApkUpdateValidator.STATUS_NOT_NEWER,
                ApkUpdateValidator.verifyApkArchive(validSigned, 29, MAX_BYTES, sameVerInspector));

        FakeInspector downgradeInspector = defaultSingleSignerInspector();
        downgradeInspector.putArchive(validSigned, APP_PKG, INSTALLED_VC - 1);
        assertEquals(
                ApkUpdateValidator.STATUS_NOT_NEWER,
                ApkUpdateValidator.verifyApkArchive(validSigned, 29, MAX_BYTES, downgradeInspector));
    }

    @Test
    public void fileReplacementAndWrongLocationFailRevalidationOnResume() throws Exception {
        File cacheDir = tempFolder.newFolder("cache-replace");
        File sourceApkA = buildSignedTestApk("release-a.apk", "release-build-A", Collections.singletonList(legitimateSignerA));
        File sourceApkB = buildSignedTestApk("release-b.apk", "release-build-B", Collections.singletonList(legitimateSignerA));

        Harness harness = new Harness(cacheDir, 33, true);
        harness.allowInstalls.set(false); // Simulate API 26+ needing "Install unknown apps" permission first
        harness.nextDownloadSource.set(sourceApkA);
        harness.registerArchive(APP_PKG, 20L);

        // 1. Initial download stages APK in private cache and requests unknown-sources permission
        harness.runDownloadAndAwait("https://github.com/inderjitsd37-lgtm/punjabi-calendar/releases/download/v1.8.0/app.apk");
        assertEquals(ApkUpdateValidator.STATUS_PERMISSION, harness.lastStatus.get());
        assertNotNull(harness.coordinator.currentPendingApk());
        assertTrue(harness.expectedTargetApk().isFile());
        assertEquals(0, harness.uiLaunchCount.get());
        harness.awaitIdle();

        // 2. Simulate unexpected file replacement while app was paused in Settings
        //    (even replaced with a different validly-signed APK whose SHA-256 differs from the pinned SHA-256!)
        copyFile(sourceApkB, harness.expectedTargetApk());
        harness.allowInstalls.set(true);

        // 3. Returning via onResume() MUST detect pinned SHA-256 mismatch, delete the file, clear pending state, and block install
        harness.runResumeAndAwait();
        assertEquals(ApkUpdateValidator.STATUS_BAD_APK, harness.lastStatus.get());
        assertNull(harness.coordinator.currentPendingApk());
        assertFalse("Replaced APK must be deleted immediately on failed revalidation", harness.expectedTargetApk().exists());
        assertEquals(0, harness.uiLaunchCount.get());

        // 4. Also verify location mismatch is rejected directly by revalidatePendingApk
        byte[] validSha = ApkUpdateValidator.sha256OfFile(sourceApkA, MAX_BYTES);
        ApkUpdateValidator.PendingApk wrongLocationPending = new ApkUpdateValidator.PendingApk(sourceApkA, validSha);
        assertEquals(
                ApkUpdateValidator.STATUS_BAD_APK,
                ApkUpdateValidator.revalidatePendingApk(
                        wrongLocationPending,
                        harness.expectedTargetApk(),
                        33,
                        MAX_BYTES,
                        harness.adapter));
    }

    @Test
    public void retryAndResumeRevalidateOffUiThreadAndClearPendingState() throws Exception {
        File cacheDir = tempFolder.newFolder("cache-flow");
        File validApk = buildSignedTestApk("release-v21.apk", "clean-v21", Collections.singletonList(legitimateSignerA));

        Harness harness = new Harness(cacheDir, 31, true);
        harness.allowInstalls.set(false);
        harness.nextDownloadSource.set(validApk);
        harness.registerArchive(APP_PKG, 21L);

        String url = "https://github.com/inderjitsd37-lgtm/punjabi-calendar/releases/download/v1.8.1/app.apk";

        // Step 1: Fresh download -> stages to cache/update/PunjabiCalendar-update.apk & asks permission
        harness.runDownloadAndAwait(url);
        assertEquals(ApkUpdateValidator.STATUS_PERMISSION, harness.lastStatus.get());
        assertEquals(1, harness.downloadCount.get());
        assertEquals(1, harness.settingsOpenCount.get());
        assertNotNull(harness.coordinator.currentPendingApk());
        assertFalse("Verification must never run on UI thread", harness.verifiedOnUiThread.get());
        harness.awaitIdle();

        // Step 2: Retry while permission is STILL denied -> revalidates existing pending file without re-downloading
        harness.runDownloadAndAwait(url);
        assertEquals(ApkUpdateValidator.STATUS_PERMISSION, harness.lastStatus.get());
        assertEquals(1, harness.downloadCount.get());
        assertEquals(2, harness.settingsOpenCount.get());
        assertNotNull(harness.coordinator.currentPendingApk());
        harness.awaitIdle();

        // Step 3: User grants permission and returns -> onResume() revalidates off UI thread, launches installer, clears pending state
        harness.allowInstalls.set(true);
        harness.runResumeAndAwait();
        assertEquals(ApkUpdateValidator.STATUS_INSTALLING, harness.lastStatus.get());
        assertEquals(1, harness.uiLaunchCount.get());
        assertNull("Pending state must be cleared after installer handoff", harness.coordinator.currentPendingApk());
        assertTrue("API 24+ keeps verified target in private cache for UpdateApkProvider read", harness.expectedTargetApk().isFile());
        assertFalse("onResume revalidation must run off UI thread", harness.verifiedOnUiThread.get());
    }

    @Test
    public void api21SessionWorkerFlowStreamsVerifiedDigestAndCleansCacheFile() throws Exception {
        File cacheDir = tempFolder.newFolder("cache-api22");
        File validApk = buildSignedTestApk("release-api22.apk", "lollipop-v22", Collections.singletonList(legitimateSignerA));
        byte[] expectedDigest = ApkUpdateValidator.sha256OfFile(validApk, MAX_BYTES);

        Harness harness = new Harness(cacheDir, 22, false);
        harness.allowInstalls.set(true);
        harness.nextDownloadSource.set(validApk);
        harness.registerArchive(APP_PKG, 22L);

        harness.runDownloadAndAwait("https://github.com/inderjitsd37-lgtm/punjabi-calendar/releases/download/v1.8.2/app.apk");
        assertEquals(ApkUpdateValidator.STATUS_INSTALLING, harness.lastStatus.get());
        assertEquals(1, harness.workerSessionLaunchCount.get());
        assertArrayEquals(expectedDigest, harness.lastWorkerExpectedSha256.get());
        assertNull(harness.coordinator.currentPendingApk());
        assertFalse("API 21-23 staged cache file should be cleaned after session stream", harness.expectedTargetApk().exists());
    }

    @Test
    public void concurrentCallsAreSerializedWithoutDuplicateInstall() throws Exception {
        File cacheDir = tempFolder.newFolder("cache-concurrent");
        File validApk = buildSignedTestApk("release-concurrent.apk", "concurrent-v23", Collections.singletonList(legitimateSignerA));

        Harness harness = new Harness(cacheDir, 30, true);
        harness.allowInstalls.set(false);
        harness.nextDownloadSource.set(validApk);
        harness.registerArchive(APP_PKG, 23L);
        String url = "https://github.com/inderjitsd37-lgtm/punjabi-calendar/releases/download/v1.8.3/app.apk";

        harness.runDownloadAndAwait(url);
        assertNotNull(harness.coordinator.currentPendingApk());
        harness.awaitIdle();

        // Hold onResume inside archive inspection, so the retry certainly arrives while it is running
        harness.allowInstalls.set(true);
        CountDownLatch releaseInspection = new CountDownLatch(1);
        harness.inspectionGate = releaseInspection;
        harness.expectStatusLatch = new CountDownLatch(1);
        harness.coordinator.onResumeIfPermitted();
        assertTrue("onResume must reach inspection", harness.inspectionEntered.await(5, TimeUnit.SECONDS));
        assertTrue(harness.coordinator.isRunning());
        harness.coordinator.startDownloadOrRetry(url);
        releaseInspection.countDown();
        assertTrue(harness.expectStatusLatch.await(5, TimeUnit.SECONDS));
        harness.awaitQueuedWork();
        harness.awaitIdle();

        assertEquals("Concurrent resume + retry must launch installer only once", 1, harness.uiLaunchCount.get());
        assertEquals("Concurrent retry must not download again", 1, harness.downloadCount.get());
        assertNull(harness.coordinator.currentPendingApk());
    }

    @Test
    public void updateInstallReceiverValidatesSystemTargetSessionAndFlags() {
        // Valid system package installer confirmation target
        assertTrue(UpdateInstallReceiver.isSafeConfirmationParameters(
                UpdateInstallReceiver.ACTION_INSTALL_COMMIT,
                42,
                42,
                APP_PKG,
                null,
                null,
                "com.google.android.packageinstaller",
                "com.android.packageinstaller.PackageInstallerActivity",
                ApplicationInfo.FLAG_SYSTEM));

        assertTrue(UpdateInstallReceiver.isSafeConfirmationParameters(
                UpdateInstallReceiver.ACTION_INSTALL_COMMIT,
                7,
                7,
                APP_PKG,
                "package",
                null,
                "com.android.packageinstaller",
                "com.android.packageinstaller.InstallStart",
                ApplicationInfo.FLAG_UPDATED_SYSTEM_APP));

        // Reject third-party non-system package
        assertFalse(UpdateInstallReceiver.isSafeConfirmationParameters(
                UpdateInstallReceiver.ACTION_INSTALL_COMMIT,
                42,
                42,
                APP_PKG,
                null,
                null,
                "com.evil.fakeinstaller",
                "com.evil.fakeinstaller.FakeActivity",
                0));

        // Reject mismatched session IDs or negative session IDs
        assertFalse(UpdateInstallReceiver.isSafeConfirmationParameters(
                UpdateInstallReceiver.ACTION_INSTALL_COMMIT,
                42,
                43,
                APP_PKG,
                null,
                null,
                "com.google.android.packageinstaller",
                "com.android.packageinstaller.PackageInstallerActivity",
                ApplicationInfo.FLAG_SYSTEM));

        // Reject file:// or confused-deputy content:// pointing to own package providers
        assertFalse(UpdateInstallReceiver.isSafeConfirmationParameters(
                UpdateInstallReceiver.ACTION_INSTALL_COMMIT,
                42,
                42,
                APP_PKG,
                "file",
                null,
                "com.google.android.packageinstaller",
                "com.android.packageinstaller.PackageInstallerActivity",
                ApplicationInfo.FLAG_SYSTEM));

        assertFalse(UpdateInstallReceiver.isSafeConfirmationParameters(
                UpdateInstallReceiver.ACTION_INSTALL_COMMIT,
                42,
                42,
                APP_PKG,
                "content",
                APP_PKG + ".shareprovider",
                "com.google.android.packageinstaller",
                "com.android.packageinstaller.PackageInstallerActivity",
                ApplicationInfo.FLAG_SYSTEM));

        // Verify URI grant flags are stripped while NEW_TASK is enforced
        int dirtyFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION;
        int cleanFlags = UpdateInstallReceiver.sanitizeConfirmationFlags(dirtyFlags);
        assertEquals(0, cleanFlags & dirtyFlags);
        assertTrue((cleanFlags & Intent.FLAG_ACTIVITY_NEW_TASK) != 0);
    }

    @Test
    public void api21To23AcceptsMatchingSignersAndStillBlocksOldVersions() throws Exception {
        File apk = buildSignedTestApk("v1-v2-v3.apk", "payload", Collections.singletonList(legitimateSignerA));
        for (int sdk : new int[]{21, 22, 23}) {
            FakeInspector inspector = defaultSingleSignerInspector();
            inspector.putArchive(apk, APP_PKG, INSTALLED_VC + 1);
            assertNull("API " + sdk, ApkUpdateValidator.verifyApkArchive(apk, sdk, MAX_BYTES, inspector));

            for (long oldVc : new long[]{INSTALLED_VC, INSTALLED_VC - 1}) {
                inspector.putArchive(apk, APP_PKG, oldVc);
                assertEquals(
                        ApkUpdateValidator.STATUS_NOT_NEWER,
                        ApkUpdateValidator.verifyApkArchive(apk, sdk, MAX_BYTES, inspector));
            }
        }
    }

    @Test
    public void v1OnlyApkIsRejectedOnEveryApiLevel() throws Exception {
        File unsigned = buildUnsignedZip("unsigned-v1-only.apk", "payload");
        File v1Only = tempFolder.newFile("v1-only.apk");
        signApk(unsigned, v1Only, Collections.singletonList(legitimateSignerA), true, false, false, false);
        FakeInspector inspector = defaultSingleSignerInspector();
        inspector.putArchive(v1Only, APP_PKG, 20L);
        // The v1 signature itself is valid and by the right signer: only the missing v2/v3 is wrong
        assertArrayEquals(legitimateSignerA.encodedCert, inspector.readArchiveV1Signers(v1Only).get(0));

        for (int sdk : new int[]{21, 23, 24, 28, 34}) {
            assertEquals(
                    "API " + sdk,
                    ApkUpdateValidator.STATUS_BAD_APK,
                    ApkUpdateValidator.verifyApkArchive(v1Only, sdk, MAX_BYTES, inspector));
        }
    }

    @Test
    public void v1SignerDifferentFromV2SignerIsRejectedOnApi21To23() throws Exception {
        File unsigned = buildUnsignedZip("unsigned-mixed.apk", "payload");
        File v1ByB = tempFolder.newFile("v1-by-b.apk");
        signApk(unsigned, v1ByB, Collections.singletonList(attackerSignerB), true, false, false, false);
        File mixed = tempFolder.newFile("v1-b-v2-a.apk");
        signApk(v1ByB, mixed, Collections.singletonList(legitimateSignerA), false, true, false, true);
        FakeInspector inspector = defaultSingleSignerInspector();
        inspector.putArchive(mixed, APP_PKG, 20L);
        assertArrayEquals(attackerSignerB.encodedCert, inspector.readArchiveV1Signers(mixed).get(0));

        for (int sdk : new int[]{21, 23}) {
            assertEquals(
                    "API " + sdk,
                    ApkUpdateValidator.STATUS_BAD_APK,
                    ApkUpdateValidator.verifyApkArchive(mixed, sdk, MAX_BYTES, inspector));
        }
        // API 24+ installs by the v2 signer, so this proves the rejection above came from the v1 check
        assertNull(ApkUpdateValidator.verifyApkArchive(mixed, 24, MAX_BYTES, inspector));
    }

    @Test
    public void missingOrUnexpectedV1SignerResultIsRejectedOnApi21To23() throws Exception {
        File valid = buildSignedTestApk("valid-v1-result.apk", "payload", Collections.singletonList(legitimateSignerA));
        byte[] a = legitimateSignerA.encodedCert;
        byte[] b = attackerSignerB.encodedCert;
        List<List<byte[]>> badResults = Arrays.asList(
                null,
                Collections.<byte[]>emptyList(),
                Collections.<byte[]>singletonList(null),
                Collections.singletonList(new byte[0]),
                Collections.singletonList(b),
                Arrays.asList(a, b),
                Arrays.asList(a, a));
        for (int sdk : new int[]{21, 23}) {
            for (int i = 0; i < badResults.size(); i++) {
                final List<byte[]> result = badResults.get(i);
                FakeInspector inspector = new FakeInspector(APP_PKG, INSTALLED_VC, Collections.singletonList(a)) {
                    @Override
                    public List<byte[]> readArchiveV1Signers(File apkFile) {
                        return result;
                    }
                };
                inspector.putArchive(valid, APP_PKG, 20L);
                assertEquals(
                        "API " + sdk + " case " + i,
                        ApkUpdateValidator.STATUS_BAD_APK,
                        ApkUpdateValidator.verifyApkArchive(valid, sdk, MAX_BYTES, inspector));
            }

            FakeInspector throwing = new FakeInspector(APP_PKG, INSTALLED_VC, Collections.singletonList(a)) {
                @Override
                public List<byte[]> readArchiveV1Signers(File apkFile) {
                    throw new IllegalStateException("platform parser failed");
                }
            };
            throwing.putArchive(valid, APP_PKG, 20L);
            assertEquals(
                    ApkUpdateValidator.STATUS_BAD_APK,
                    ApkUpdateValidator.verifyApkArchive(valid, sdk, MAX_BYTES, throwing));
        }

        // A real APK with v2+v3 but no v1 signature cannot be installed by API 21-23
        File noV1 = tempFolder.newFile("no-v1.apk");
        signApk(buildUnsignedZip("unsigned-no-v1.apk", "payload"), noV1,
                Collections.singletonList(legitimateSignerA), false, true, true, false);
        FakeInspector inspector = defaultSingleSignerInspector();
        inspector.putArchive(noV1, APP_PKG, 20L);
        assertEquals(
                ApkUpdateValidator.STATUS_BAD_APK,
                ApkUpdateValidator.verifyApkArchive(noV1, 23, MAX_BYTES, inspector));
        assertNull(ApkUpdateValidator.verifyApkArchive(noV1, 24, MAX_BYTES, inspector));
    }

    @Test
    public void minCheckedPlatformNeverFallsBelowApi24() {
        assertEquals(24, ApkUpdateValidator.minCheckedPlatform(21));
        assertEquals(24, ApkUpdateValidator.minCheckedPlatform(23));
        assertEquals(24, ApkUpdateValidator.minCheckedPlatform(24));
        assertEquals(28, ApkUpdateValidator.minCheckedPlatform(28));
        assertEquals(34, ApkUpdateValidator.minCheckedPlatform(34));
    }

    /**
     * Guards the production call, not just the calculation. Below 24 apksig demands a v1 signature (and
     * on API 21-23 crashes parsing it), so an APK without v1 only passes apksig if 24 is really used.
     * The v1 signer result is supplied here to get past the separate platform check.
     */
    @Test
    public void productionVerificationNeverAsksApksigToCheckBelowApi24() throws Exception {
        File noV1 = tempFolder.newFile("no-v1-min-platform.apk");
        signApk(buildUnsignedZip("unsigned-no-v1-min-platform.apk", "payload"), noV1,
                Collections.singletonList(legitimateSignerA), false, true, true, false);
        List<byte[]> signerA = Collections.singletonList(legitimateSignerA.encodedCert);
        FakeInspector inspector = new FakeInspector(APP_PKG, INSTALLED_VC, signerA) {
            @Override
            public List<byte[]> readArchiveV1Signers(File apkFile) {
                return signerA;
            }
        };
        inspector.putArchive(noV1, APP_PKG, 20L);

        for (int sdk : new int[]{21, 22, 23}) {
            assertNull("API " + sdk, ApkUpdateValidator.verifyApkArchive(noV1, sdk, MAX_BYTES, inspector));
        }
    }

    @Test
    public void linkageErrorInsideApksigIsReportedAsBadApk() throws Exception {
        File valid = buildSignedTestApk("valid-linkage.apk", "payload", Collections.singletonList(legitimateSignerA));
        FakeInspector inspector = defaultSingleSignerInspector();
        inspector.putArchive(valid, APP_PKG, 20L);
        for (LinkageError error : new LinkageError[]{
                new NoSuchMethodError("getDeclaredAnnotation"),
                new NoClassDefFoundError("missing"),
                new ExceptionInInitializerError("init")}) {
            for (int sdk : new int[]{21, 23, 34}) {
                assertEquals(
                        ApkUpdateValidator.STATUS_BAD_APK,
                        ApkUpdateValidator.verifyApkArchive(valid, sdk, MAX_BYTES, inspector, (apk, api) -> {
                            throw error;
                        }));
            }
        }
    }

    @Test
    public void lockIsReleasedAfterVerificationFailure() throws Exception {
        String url = "https://github.com/inderjitsd37-lgtm/punjabi-calendar/releases/download/v1.8.4/app.apk";
        File validApk = buildSignedTestApk("release-lock.apk", "lock", Collections.singletonList(legitimateSignerA));
        File tampered = buildSignedTestApk("tampered-lock.apk", "LOCK_MARKER", Collections.singletonList(legitimateSignerA));
        byte[] raw = Files.readAllBytes(tampered.toPath());
        raw[indexOf(raw, "LOCK_MARKER".getBytes(StandardCharsets.UTF_8))] ^= 0x01;
        Files.write(tampered.toPath(), raw);

        for (int sdk : new int[]{22, 30}) {
            AtomicBoolean linkageBroken = new AtomicBoolean(false);
            Harness harness = new Harness(tempFolder.newFolder("cache-lock-" + sdk), sdk, sdk >= 24, linkageBroken);
            harness.registerArchive(APP_PKG, 24L);

            // 1. Tampered download
            harness.nextDownloadSource.set(tampered);
            harness.runDownloadAndAwait(url);
            harness.assertFailedAndIdle();

            // 2. LinkageError during the first check of a fresh download
            harness.nextDownloadSource.set(validApk);
            linkageBroken.set(true);
            harness.runDownloadAndAwait(url);
            harness.assertFailedAndIdle();

            // 3. LinkageError while revalidating a pending APK in onResume()
            linkageBroken.set(false);
            harness.allowInstalls.set(false);
            harness.runDownloadAndAwait(url);
            assertEquals(ApkUpdateValidator.STATUS_PERMISSION, harness.lastStatus.get());
            harness.awaitIdle();
            harness.allowInstalls.set(true);
            linkageBroken.set(true);
            harness.runResumeAndAwait();
            harness.assertFailedAndIdle();

            // 4. The lock is free: a good update still goes through
            linkageBroken.set(false);
            harness.runDownloadAndAwait(url);
            assertEquals(ApkUpdateValidator.STATUS_INSTALLING, harness.lastStatus.get());
            assertEquals(1, harness.uiLaunchCount.get() + harness.workerSessionLaunchCount.get());
        }
    }

    // ---- Test Helpers ----

    /**
     * Stands in for API 21-23 getPackageArchiveInfo(GET_SIGNATURES): really verifies v1 on every entry
     * outside META-INF and requires the same signers throughout. Null when v1 is missing or invalid.
     */
    private static List<byte[]> readV1SignersLikeOldPlatform(File apk) {
        List<byte[]> signers = null;
        try (JarFile jar = new JarFile(apk, true)) {
            byte[] buf = new byte[8192];
            for (JarEntry entry : Collections.list(jar.entries())) {
                if (entry.isDirectory() || entry.getName().startsWith("META-INF/")) continue;
                try (java.io.InputStream in = jar.getInputStream(entry)) {
                    while (in.read(buf) != -1) {
                        // Reading the whole entry is what verifies it
                    }
                }
                if (entry.getCodeSigners() == null) return null;
                List<byte[]> current = new ArrayList<>();
                for (java.security.CodeSigner signer : entry.getCodeSigners()) {
                    current.add(signer.getSignerCertPath().getCertificates().get(0).getEncoded());
                }
                if (signers == null) {
                    signers = current;
                } else if (!Arrays.deepEquals(signers.toArray(), current.toArray())) {
                    return null;
                }
            }
        } catch (Exception e) {
            return null;
        }
        return signers;
    }

    private FakeInspector defaultSingleSignerInspector() {
        return new FakeInspector(
                APP_PKG,
                INSTALLED_VC,
                ApkUpdateValidator.extractInstalledSignerBytesApi28(false, new byte[][]{legitimateSignerA.encodedCert}));
    }

    private static class FakeInspector implements ApkUpdateValidator.PackageInspector {
        private final ApkUpdateValidator.InstalledAppIdentity installed;
        private final Map<String, ApkUpdateValidator.ArchiveMetadata> archives = new HashMap<>();

        FakeInspector(String pkg, long vc, List<byte[]> signerCerts) {
            this.installed = new ApkUpdateValidator.InstalledAppIdentity(pkg, vc, signerCerts);
        }

        void putArchive(File apk, String pkg, long vc) throws IOException {
            archives.put(apk.getCanonicalPath(), new ApkUpdateValidator.ArchiveMetadata(pkg, vc));
        }

        @Override
        public ApkUpdateValidator.ArchiveMetadata readArchiveMetadata(File apkFile) {
            try {
                return archives.get(apkFile.getCanonicalPath());
            } catch (IOException e) {
                return null;
            }
        }

        @Override
        public ApkUpdateValidator.InstalledAppIdentity readInstalledIdentity() {
            return installed;
        }

        @Override
        public List<byte[]> readArchiveV1Signers(File apkFile) {
            return readV1SignersLikeOldPlatform(apkFile);
        }
    }

    private static final class Harness {
        private final File cacheDir;
        private final int sdkInt;
        private final boolean uiInstaller;
        private final long uiThreadId;
        private final ExecutorService workerPool = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "test-apk-worker");
            t.setDaemon(true);
            return t;
        });

        final AtomicBoolean allowInstalls = new AtomicBoolean(true);
        final AtomicReference<File> nextDownloadSource = new AtomicReference<>();
        final AtomicReference<String> lastStatus = new AtomicReference<>();
        final AtomicInteger downloadCount = new AtomicInteger();
        final AtomicInteger settingsOpenCount = new AtomicInteger();
        final AtomicInteger uiLaunchCount = new AtomicInteger();
        final AtomicInteger workerSessionLaunchCount = new AtomicInteger();
        final AtomicReference<byte[]> lastWorkerExpectedSha256 = new AtomicReference<>();
        final AtomicBoolean verifiedOnUiThread = new AtomicBoolean(false);
        volatile String archivePkg = APP_PKG;
        volatile long archiveVc = 20L;
        /** When set, archive inspection signals inspectionEntered and then waits for this latch. */
        volatile CountDownLatch inspectionGate;
        final CountDownLatch inspectionEntered = new CountDownLatch(1);
        volatile CountDownLatch expectStatusLatch;

        final ApkUpdateValidator.PlatformAdapter adapter;
        final ApkUpdateValidator.Coordinator coordinator;

        Harness(File cacheDir, int sdkInt, boolean uiInstaller) {
            this(cacheDir, sdkInt, uiInstaller, null);
        }

        /** linkageBroken: while true, the signature check fails like apksig on an Android missing an API. */
        Harness(File cacheDir, int sdkInt, boolean uiInstaller, AtomicBoolean linkageBroken) {
            this.cacheDir = cacheDir;
            this.sdkInt = sdkInt;
            this.uiInstaller = uiInstaller;
            this.uiThreadId = Thread.currentThread().getId();
            this.adapter = new ApkUpdateValidator.PlatformAdapter() {
                @Override
                public int sdkInt() {
                    return Harness.this.sdkInt;
                }

                @Override
                public long maxApkBytes() {
                    return MAX_BYTES;
                }

                @Override
                public File expectedApkFile() {
                    return Harness.this.expectedTargetApk();
                }

                @Override
                public void downloadToStageFile(String apkUrl, File stageFile) throws IOException {
                    downloadCount.incrementAndGet();
                    File src = nextDownloadSource.get();
                    if (src == null) throw new IOException("No source APK");
                    copyFile(src, stageFile);
                }

                @Override
                public boolean canRequestPackageInstalls() {
                    return allowInstalls.get();
                }

                @Override
                public void runUiAction(ApkUpdateValidator.UiAction action, ApkUpdateValidator.BoolCallback callback) {
                    boolean ok = false;
                    try {
                        ok = action.run();
                    } catch (Exception ignored) {
                        ok = false;
                    }
                    callback.onResult(ok);
                }

                @Override
                public boolean openUnknownSourcesSettingsUi() {
                    settingsOpenCount.incrementAndGet();
                    return true;
                }

                @Override
                public boolean usesUiThreadInstallerLaunch() {
                    return Harness.this.uiInstaller;
                }

                @Override
                public boolean launchInstallerUi(File verifiedApk) {
                    if (!verifiedApk.isFile()) return false;
                    uiLaunchCount.incrementAndGet();
                    return true;
                }

                @Override
                public boolean launchInstallerOnWorker(File verifiedApk, byte[] expectedSha256) throws Exception {
                    if (!verifiedApk.isFile()) return false;
                    byte[] actual = ApkUpdateValidator.sha256OfFile(verifiedApk, MAX_BYTES);
                    if (!Arrays.equals(expectedSha256, actual)) return false;
                    lastWorkerExpectedSha256.set(expectedSha256);
                    workerSessionLaunchCount.incrementAndGet();
                    return true;
                }

                @Override
                public void onUpdateStatus(String status) {
                    lastStatus.set(status);
                    CountDownLatch latch = expectStatusLatch;
                    if (latch != null) {
                        latch.countDown();
                    }
                }

                @Override
                public ApkUpdateValidator.ArchiveMetadata readArchiveMetadata(File apkFile) {
                    if (Thread.currentThread().getId() == uiThreadId) {
                        verifiedOnUiThread.set(true);
                    }
                    CountDownLatch gate = inspectionGate;
                    if (gate != null) {
                        inspectionEntered.countDown();
                        try {
                            if (!gate.await(5, TimeUnit.SECONDS)) return null;
                        } catch (InterruptedException e) {
                            return null;
                        }
                    }
                    return new ApkUpdateValidator.ArchiveMetadata(archivePkg, archiveVc);
                }

                @Override
                public ApkUpdateValidator.InstalledAppIdentity readInstalledIdentity() {
                    if (Thread.currentThread().getId() == uiThreadId) {
                        verifiedOnUiThread.set(true);
                    }
                    return new ApkUpdateValidator.InstalledAppIdentity(
                            APP_PKG,
                            INSTALLED_VC,
                            Collections.singletonList(legitimateSignerA.encodedCert));
                }

                @Override
                public List<byte[]> readArchiveV1Signers(File apkFile) {
                    return readV1SignersLikeOldPlatform(apkFile);
                }
            };
            this.coordinator = linkageBroken == null
                    ? new ApkUpdateValidator.Coordinator(adapter, workerPool)
                    : new ApkUpdateValidator.Coordinator(adapter, workerPool, (apk, api) -> {
                        if (linkageBroken.get()) throw new NoSuchMethodError("simulated missing API");
                        return Collections.singletonList(verifiedV2Signer(apk));
                    });
        }

        /** The status arrives just before the lock is released, so wait briefly for the release. */
        void awaitIdle() throws InterruptedException {
            for (int i = 0; i < 500 && coordinator.isRunning(); i++) {
                Thread.sleep(10L);
            }
            assertFalse("Update lock must be released", coordinator.isRunning());
        }

        /** The worker is a single FIFO thread: once this returns, everything queued earlier has finished. */
        void awaitQueuedWork() throws Exception {
            workerPool.submit(() -> { }).get(5, TimeUnit.SECONDS);
        }

        void assertFailedAndIdle() throws InterruptedException {
            assertEquals(ApkUpdateValidator.STATUS_BAD_APK, lastStatus.get());
            awaitIdle();
            assertNull(coordinator.currentPendingApk());
            assertFalse(expectedTargetApk().exists());
            assertEquals(0, uiLaunchCount.get() + workerSessionLaunchCount.get());
        }

        File expectedTargetApk() {
            return new File(new File(cacheDir, UpdateApkProvider.DIR_NAME), UpdateApkProvider.APK_NAME);
        }

        void registerArchive(String pkg, long vc) {
            this.archivePkg = pkg;
            this.archiveVc = vc;
        }

        void runDownloadAndAwait(String url) throws InterruptedException {
            expectStatusLatch = new CountDownLatch(1);
            coordinator.startDownloadOrRetry(url);
            assertTrue("Timed out waiting for update status", expectStatusLatch.await(5, TimeUnit.SECONDS));
        }

        void runResumeAndAwait() throws InterruptedException {
            expectStatusLatch = new CountDownLatch(1);
            coordinator.onResumeIfPermitted();
            assertTrue("Timed out waiting for resume status", expectStatusLatch.await(5, TimeUnit.SECONDS));
        }
    }

    private File buildUnsignedZip(String fileName, String webContent) throws IOException {
        File zipFile = tempFolder.newFile(fileName);
        byte[] manifestBytes = buildMinimalBinaryAndroidManifest();
        byte[] htmlBytes = webContent.getBytes(StandardCharsets.UTF_8);
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zipFile))) {
            zos.setLevel(ZipOutputStream.STORED);
            writeStoredEntry(zos, "AndroidManifest.xml", manifestBytes);
            writeStoredEntry(zos, "classes.dex", new byte[]{0x64, 0x65, 0x78, 0x0a, 0x30, 0x33, 0x35, 0x00});
            writeStoredEntry(zos, "assets/www/index.html", htmlBytes);
        }
        return zipFile;
    }

    private File buildSignedTestApk(String fileName, String webContent, List<TestKeyAndCert> signers) throws Exception {
        File unsigned = buildUnsignedZip("unsigned-" + fileName, webContent);
        File signed = tempFolder.newFile(fileName);
        // APK Sig Scheme v3 supports a single signer
        signApk(unsigned, signed, signers, true, true, signers.size() == 1, false);
        return signed;
    }

    private static byte[] verifiedV2Signer(File apk) throws Exception {
        com.android.apksig.ApkVerifier.Result result = new com.android.apksig.ApkVerifier.Builder(apk)
                .setMinCheckedPlatformVersion(24).build().verify();
        if (!result.isVerified()) throw new SecurityException("not verified");
        return result.getSignerCertificates().get(0).getEncoded();
    }

    private static void signApk(File input, File output, List<TestKeyAndCert> signers,
                                boolean v1, boolean v2, boolean v3, boolean keepOtherSignatures) throws Exception {
        List<ApkSigner.SignerConfig> configs = new ArrayList<>(signers.size());
        for (int i = 0; i < signers.size(); i++) {
            TestKeyAndCert s = signers.get(i);
            configs.add(new ApkSigner.SignerConfig.Builder(
                    "signer" + i,
                    s.keyPair.getPrivate(),
                    Collections.singletonList(s.certificate))
                    .build());
        }
        ApkSigner apkSigner = new ApkSigner.Builder(configs)
                .setInputApk(input)
                .setOutputApk(output)
                .setMinSdkVersion(21)
                .setV1SigningEnabled(v1)
                .setV2SigningEnabled(v2)
                .setV3SigningEnabled(v3)
                .setOtherSignersSignaturesPreserved(keepOtherSignatures)
                .build();
        apkSigner.sign();
    }

    private static void writeStoredEntry(ZipOutputStream zos, String name, byte[] data) throws IOException {
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(data);
        ZipEntry entry = new ZipEntry(name);
        entry.setMethod(ZipEntry.STORED);
        entry.setSize(data.length);
        entry.setCompressedSize(data.length);
        entry.setCrc(crc.getValue());
        zos.putNextEntry(entry);
        zos.write(data);
        zos.closeEntry();
    }

    /**
     * Builds a valid minimal binary AndroidManifest.xml (RES_XML_TYPE = 0x0003 with an empty
     * RES_STRING_POOL_TYPE = 0x0001 and a <manifest/> element) so apksig's AndroidBinXmlParser
     * parses targetSandboxVersion / minSdkVersion cleanly without external fixture files.
     */
    private static byte[] buildMinimalBinaryAndroidManifest() {
        byte[] utf8Manifest = "manifest".getBytes(StandardCharsets.UTF_8);
        // String pool with 1 UTF-8 string ("manifest")
        ByteArrayOutputStream spData = new ByteArrayOutputStream();
        spData.write(utf8Manifest.length);
        spData.write(utf8Manifest.length);
        spData.write(utf8Manifest, 0, utf8Manifest.length);
        spData.write(0);
        while (spData.size() % 4 != 0) {
            spData.write(0);
        }
        byte[] stringBytes = spData.toByteArray();
        int spHeaderSize = 28;
        int spStringsStart = spHeaderSize + 4; // 1 uint32 offset
        int spChunkSize = spStringsStart + stringBytes.length;

        int startElemSize = 36;
        int endElemSize = 24;
        int xmlHeaderSize = 8;
        int totalSize = xmlHeaderSize + spChunkSize + startElemSize + endElemSize;

        ByteBuffer buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN);
        // RES_XML_TYPE header
        buf.putShort((short) 0x0003);
        buf.putShort((short) xmlHeaderSize);
        buf.putInt(totalSize);

        // RES_STRING_POOL_TYPE chunk
        buf.putShort((short) 0x0001);
        buf.putShort((short) spHeaderSize);
        buf.putInt(spChunkSize);
        buf.putInt(1); // stringCount
        buf.putInt(0); // styleCount
        buf.putInt(1 << 8); // UTF8_FLAG
        buf.putInt(spStringsStart);
        buf.putInt(0); // stylesStart
        buf.putInt(0); // offset[0] = 0
        buf.put(stringBytes);

        // RES_XML_START_ELEMENT_TYPE (<manifest>)
        buf.putShort((short) 0x0102);
        buf.putShort((short) 16);
        buf.putInt(startElemSize);
        buf.putInt(1); // lineNumber
        buf.putInt(-1); // comment
        buf.putInt(-1); // ns
        buf.putInt(0); // name = string[0] ("manifest")
        buf.putShort((short) 20); // attributeStart
        buf.putShort((short) 20); // attributeSize
        buf.putShort((short) 0); // attributeCount
        buf.putShort((short) 0); // idIndex
        buf.putShort((short) 0); // classIndex
        buf.putShort((short) 0); // styleIndex

        // RES_XML_END_ELEMENT_TYPE (</manifest>)
        buf.putShort((short) 0x0103);
        buf.putShort((short) 16);
        buf.putInt(endElemSize);
        buf.putInt(1); // lineNumber
        buf.putInt(-1); // comment
        buf.putInt(-1); // ns
        buf.putInt(0); // name = "manifest"
        return buf.array();
    }

    /**
     * Generates a fresh ephemeral in-memory EC P-256 keypair and self-signed DER X.509v3
     * certificate purely via standard java.security APIs (zero real keys or external files used).
     */
    private static TestKeyAndCert generateEphemeralEcSigner(String commonName) throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(new ECGenParameterSpec("secp256r1"), new SecureRandom());
        KeyPair kp = kpg.generateKeyPair();

        // AlgorithmIdentifier for ecdsa-with-SHA256 (1.2.840.10045.4.3.2)
        byte[] ecdsaSha256AlgId = derSeq(derOid(new byte[]{0x2A, (byte) 0x86, 0x48, (byte) 0xCE, 0x3D, 0x04, 0x03, 0x02}));
        String cnValue = commonName.startsWith("CN=") ? commonName.substring(3) : commonName;
        byte[] dn = derSeq(derSet(derSeq(
                derOid(new byte[]{0x55, 0x04, 0x03}),
                derTag((byte) 0x0C, cnValue.getBytes(StandardCharsets.UTF_8)))));
        byte[] validity = derSeq(
                derTag((byte) 0x17, "250101000000Z".getBytes(StandardCharsets.US_ASCII)),
                derTag((byte) 0x17, "350101000000Z".getBytes(StandardCharsets.US_ASCII)));

        byte[] serialBytes = new byte[16];
        new SecureRandom().nextBytes(serialBytes);
        serialBytes[0] &= 0x7F;
        if (serialBytes[0] == 0) serialBytes[0] = 1;

        byte[] tbs = derSeq(
                derTag((byte) 0xA0, derInt(BigInteger.valueOf(2))), // v3
                derInt(new BigInteger(1, serialBytes)),
                ecdsaSha256AlgId,
                dn,
                validity,
                dn,
                kp.getPublic().getEncoded());

        Signature sig = Signature.getInstance("SHA256withECDSA");
        sig.initSign(kp.getPrivate());
        sig.update(tbs);
        byte[] sigBytes = sig.sign();

        byte[] bitStringPayload = new byte[sigBytes.length + 1];
        bitStringPayload[0] = 0x00;
        System.arraycopy(sigBytes, 0, bitStringPayload, 1, sigBytes.length);

        byte[] certDer = derSeq(tbs, ecdsaSha256AlgId, derTag((byte) 0x03, bitStringPayload));
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        X509Certificate cert = (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(certDer));
        cert.verify(kp.getPublic());
        return new TestKeyAndCert(kp, cert);
    }

    private static byte[] derInt(BigInteger v) {
        return derTag((byte) 0x02, v.toByteArray());
    }

    private static byte[] derOid(byte[] body) {
        return derTag((byte) 0x06, body);
    }

    private static byte[] derSet(byte[]... items) throws IOException {
        return derTag((byte) 0x31, concat(items));
    }

    private static byte[] derSeq(byte[]... items) throws IOException {
        return derTag((byte) 0x30, concat(items));
    }

    private static byte[] derTag(byte tag, byte[] content) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(tag);
        int len = content.length;
        if (len < 128) {
            out.write(len);
        } else if (len < 256) {
            out.write(0x81);
            out.write(len);
        } else {
            out.write(0x82);
            out.write((len >> 8) & 0xFF);
            out.write(len & 0xFF);
        }
        out.write(content, 0, content.length);
        return out.toByteArray();
    }

    private static byte[] concat(byte[]... parts) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            out.write(p);
        }
        return out.toByteArray();
    }

    private static void copyFile(File src, File dst) throws IOException {
        File parent = dst.getParentFile();
        if (parent != null && !parent.isDirectory()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        try (FileInputStream in = new FileInputStream(src);
             FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
        }
    }

    private static int indexOf(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }
}
