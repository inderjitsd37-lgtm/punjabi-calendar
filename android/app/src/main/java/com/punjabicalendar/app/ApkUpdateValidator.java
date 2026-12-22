package com.punjabicalendar.app;

import com.android.apksig.ApkVerifier;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Cryptographic APK update verifier, SHA-256 file pinner, and serialized background revalidation
 * coordinator for in-app APK updates (PC-SEC-01).
 */
final class ApkUpdateValidator {
    static final String STATUS_INSTALLING = "installing";
    static final String STATUS_PERMISSION = "permission";
    static final String STATUS_NOT_NEWER = "not_newer";
    static final String STATUS_BAD_APK = "bad_apk";
    static final String STATUS_DOWNLOAD_FAILED = "download_failed";
    static final String STATUS_INSTALL_FAILED = "install_failed";

    static final String STAGE_APK_NAME = UpdateApkProvider.APK_NAME + ".stage.apk";
    static final String PART_APK_NAME = UpdateApkProvider.APK_NAME + ".part";

    private ApkUpdateValidator() {
    }

    static final class PendingApk {
        final File apkFile;
        private final byte[] expectedSha256;

        PendingApk(File apkFile, byte[] expectedSha256) {
            if (apkFile == null || expectedSha256 == null || expectedSha256.length != 32) {
                throw new IllegalArgumentException("Invalid pending APK state");
            }
            this.apkFile = apkFile;
            this.expectedSha256 = expectedSha256.clone();
        }

        byte[] expectedSha256() {
            return expectedSha256.clone();
        }
    }

    static final class ArchiveMetadata {
        final String packageName;
        final long versionCode;

        ArchiveMetadata(String packageName, long versionCode) {
            this.packageName = packageName;
            this.versionCode = versionCode;
        }
    }

    static final class InstalledAppIdentity {
        final String packageName;
        final long versionCode;
        final List<byte[]> signerCertBytes;

        InstalledAppIdentity(String packageName, long versionCode, List<byte[]> signerCertBytes) {
            this.packageName = packageName;
            this.versionCode = versionCode;
            this.signerCertBytes = signerCertBytes == null
                    ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(signerCertBytes));
        }
    }

    interface PackageInspector {
        ArchiveMetadata readArchiveMetadata(File apkFile);

        InstalledAppIdentity readInstalledIdentity() throws Exception;
    }

    interface UiAction {
        boolean run() throws Exception;
    }

    interface BoolCallback {
        void onResult(boolean ok);
    }

    interface PlatformAdapter extends PackageInspector {
        int sdkInt();

        long maxApkBytes();

        File expectedApkFile();

        void downloadToStageFile(String apkUrl, File stageFile) throws IOException;

        boolean canRequestPackageInstalls();

        void runUiAction(UiAction action, BoolCallback callback);

        boolean openUnknownSourcesSettingsUi() throws Exception;

        /**
         * Returns true if installer launch uses runUiAction (API 24+ ACTION_VIEW), false if it runs
         * directly on the worker thread (API 21-23 PackageInstaller.Session).
         */
        boolean usesUiThreadInstallerLaunch();

        boolean launchInstallerUi(File verifiedApk) throws Exception;

        boolean launchInstallerOnWorker(File verifiedApk, byte[] expectedSha256) throws Exception;

        void onUpdateStatus(String status);
    }

    /** Extracts raw DER certificate bytes on API 28+ (PackageManager.GET_SIGNING_CERTIFICATES). */
    static List<byte[]> extractInstalledSignerBytesApi28(boolean hasMultipleSigners, byte[][] apkContentsSigners) {
        if (apkContentsSigners == null || apkContentsSigners.length == 0) {
            return null;
        }
        if (!hasMultipleSigners && apkContentsSigners.length != 1) {
            return null;
        }
        if (hasMultipleSigners && apkContentsSigners.length < 2) {
            return null;
        }
        List<byte[]> out = new ArrayList<>(apkContentsSigners.length);
        for (byte[] raw : apkContentsSigners) {
            if (raw == null || raw.length == 0) {
                return null;
            }
            out.add(raw.clone());
        }
        return out;
    }

    /** Extracts raw DER certificate bytes on API 21-27 (PackageManager.GET_SIGNATURES). */
    static List<byte[]> extractInstalledSignerBytesLegacy(byte[][] signatures) {
        if (signatures == null || signatures.length == 0) {
            return null;
        }
        List<byte[]> out = new ArrayList<>(signatures.length);
        for (byte[] raw : signatures) {
            if (raw == null || raw.length == 0) {
                return null;
            }
            out.add(raw.clone());
        }
        return out;
    }

    static byte[] sha256(byte[] data) throws NoSuchAlgorithmException {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return md.digest(data);
    }

    static byte[] sha256OfFile(File file, long maxBytes) throws IOException, NoSuchAlgorithmException {
        if (file == null || !file.isFile()) {
            throw new IOException("Missing APK file");
        }
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        long total = 0L;
        try (InputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > maxBytes) {
                    throw new IOException("APK exceeds maximum size");
                }
                md.update(buf, 0, n);
            }
        }
        if (total <= 0L) {
            throw new IOException("Empty APK file");
        }
        return md.digest();
    }

    /**
     * Deletes incomplete staging files (.part, .stage.apk) and, when deleteTargetApk is true, the
     * staged update APK itself inside the private internal cache update folder.
     */
    static void cleanupUpdateFiles(File expectedApkFile, boolean deleteTargetApk) {
        if (expectedApkFile == null) return;
        File dir = expectedApkFile.getParentFile();
        if (dir == null || !dir.exists()) return;
        File[] children = dir.listFiles();
        if (children == null) {
            if (deleteTargetApk) {
                //noinspection ResultOfMethodCallIgnored
                expectedApkFile.delete();
            }
            return;
        }
        for (File f : children) {
            if (f == null || !f.isFile()) continue;
            if (deleteTargetApk || !f.getName().equals(expectedApkFile.getName())) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }

    /**
     * Startup hygiene: always deletes incomplete .part / .stage.apk files immediately, and deletes
     * any old staged target APK older than maxTargetAgeMs.
     */
    static void cleanupStaleStartupFiles(File expectedApkFile, long maxTargetAgeMs) {
        if (expectedApkFile == null) return;
        cleanupUpdateFiles(expectedApkFile, false);
        if (expectedApkFile.isFile()) {
            long age = System.currentTimeMillis() - expectedApkFile.lastModified();
            if (age > maxTargetAgeMs) {
                //noinspection ResultOfMethodCallIgnored
                expectedApkFile.delete();
            }
        }
    }

    /**
     * Performs complete APK signature verification via Android's official apksig ApkVerifier,
     * compares signer certificate SHA-256 fingerprints against the installed app's signing
     * identity, and checks package name and strictly newer versionCode.
     *
     * @return null when valid and newer; otherwise STATUS_BAD_APK or STATUS_NOT_NEWER.
     */
    static String verifyApkArchive(File apkFile, int sdkInt, long maxApkBytes, PackageInspector inspector) {
        if (apkFile == null || inspector == null || sdkInt < 21 || !apkFile.isFile()) {
            return STATUS_BAD_APK;
        }
        long length = apkFile.length();
        if (length <= 0L || length > maxApkBytes) {
            return STATUS_BAD_APK;
        }

        final ApkVerifier.Result verifyResult;
        try {
            ApkVerifier verifier = new ApkVerifier.Builder(apkFile)
                    .setMinCheckedPlatformVersion(sdkInt)
                    .build();
            verifyResult = verifier.verify();
        } catch (Exception e) {
            return STATUS_BAD_APK;
        }

        if (verifyResult == null || !verifyResult.isVerified() || verifyResult.containsErrors()) {
            return STATUS_BAD_APK;
        }

        List<X509Certificate> apkCerts = verifyResult.getSignerCertificates();
        if (apkCerts == null || apkCerts.isEmpty()) {
            return STATUS_BAD_APK;
        }

        final List<byte[]> apkFingerprints = new ArrayList<>(apkCerts.size());
        try {
            for (X509Certificate cert : apkCerts) {
                if (cert == null) {
                    return STATUS_BAD_APK;
                }
                byte[] encoded = cert.getEncoded();
                if (encoded == null || encoded.length == 0) {
                    return STATUS_BAD_APK;
                }
                byte[] fp = sha256(encoded);
                if (containsDigest(apkFingerprints, fp)) {
                    // Duplicate signer certificates in a single result set are malformed/unexpected
                    return STATUS_BAD_APK;
                }
                apkFingerprints.add(fp);
            }
        } catch (Exception e) {
            return STATUS_BAD_APK;
        }

        final InstalledAppIdentity installed;
        try {
            installed = inspector.readInstalledIdentity();
        } catch (Exception e) {
            return STATUS_BAD_APK;
        }
        if (installed == null
                || installed.packageName == null
                || installed.packageName.isEmpty()
                || installed.signerCertBytes.isEmpty()) {
            return STATUS_BAD_APK;
        }

        final List<byte[]> installedFingerprints = new ArrayList<>(installed.signerCertBytes.size());
        try {
            for (byte[] certBytes : installed.signerCertBytes) {
                if (certBytes == null || certBytes.length == 0) {
                    return STATUS_BAD_APK;
                }
                byte[] fp = sha256(certBytes);
                if (!containsDigest(installedFingerprints, fp)) {
                    installedFingerprints.add(fp);
                }
            }
        } catch (Exception e) {
            return STATUS_BAD_APK;
        }

        if (!sameDigestSet(installedFingerprints, apkFingerprints)) {
            return STATUS_BAD_APK;
        }

        final ArchiveMetadata archive;
        try {
            archive = inspector.readArchiveMetadata(apkFile);
        } catch (Exception e) {
            return STATUS_BAD_APK;
        }
        if (archive == null || !installed.packageName.equals(archive.packageName)) {
            return STATUS_BAD_APK;
        }
        if (archive.versionCode <= installed.versionCode) {
            return STATUS_NOT_NEWER;
        }
        return null;
    }

    /**
     * Single pre-launch revalidation gate used across fresh download, retry, and onResume().
     * Verifies canonical private cache location, pinned SHA-256 digest, cryptographic APK
     * signatures, signer identity, package name, and strictly newer versionCode.
     */
    static String revalidatePendingApk(
            PendingApk pending,
            File expectedApkFile,
            int sdkInt,
            long maxApkBytes,
            PackageInspector inspector) {
        if (pending == null || expectedApkFile == null || inspector == null) {
            return STATUS_BAD_APK;
        }
        final File expectedCanonical;
        final File actualCanonical;
        final File expectedDirCanonical;
        try {
            File expectedParent = expectedApkFile.getParentFile();
            if (expectedParent == null) {
                return STATUS_BAD_APK;
            }
            expectedDirCanonical = expectedParent.getCanonicalFile();
            expectedCanonical = expectedApkFile.getCanonicalFile();
            actualCanonical = pending.apkFile.getCanonicalFile();
        } catch (IOException e) {
            return STATUS_BAD_APK;
        }

        if (!expectedCanonical.equals(actualCanonical)
                || !expectedDirCanonical.equals(actualCanonical.getParentFile())
                || !actualCanonical.isFile()) {
            return STATUS_BAD_APK;
        }

        final byte[] actualSha256;
        try {
            actualSha256 = sha256OfFile(actualCanonical, maxApkBytes);
        } catch (Exception e) {
            return STATUS_BAD_APK;
        }
        if (!MessageDigest.isEqual(pending.expectedSha256, actualSha256)) {
            return STATUS_BAD_APK;
        }

        return verifyApkArchive(actualCanonical, sdkInt, maxApkBytes, inspector);
    }

    private static boolean containsDigest(List<byte[]> list, byte[] target) {
        for (byte[] existing : list) {
            if (MessageDigest.isEqual(existing, target)) {
                return true;
            }
        }
        return false;
    }

    private static boolean sameDigestSet(List<byte[]> expected, List<byte[]> actual) {
        if (expected.size() != actual.size() || expected.isEmpty()) {
            return false;
        }
        for (byte[] exp : expected) {
            if (!containsDigest(actual, exp)) {
                return false;
            }
        }
        for (byte[] act : actual) {
            if (!containsDigest(expected, act)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Thread-safe coordinator that serializes all download, retry, and onResume() installer flows,
     * keeping all cryptographic verification off the UI thread.
     */
    static final class Coordinator {
        private final PlatformAdapter adapter;
        private final Executor backgroundExecutor;
        private final AtomicBoolean updateRunning = new AtomicBoolean(false);
        private volatile PendingApk pendingApk;

        Coordinator(PlatformAdapter adapter, Executor backgroundExecutor) {
            this.adapter = adapter;
            this.backgroundExecutor = backgroundExecutor;
        }

        PendingApk currentPendingApk() {
            return pendingApk;
        }

        boolean isRunning() {
            return updateRunning.get();
        }

        void startDownloadOrRetry(final String apkUrl) {
            if (!updateRunning.compareAndSet(false, true)) {
                return;
            }
            try {
                backgroundExecutor.execute(() -> {
                    boolean handedOffToUi = false;
                    try {
                        if (pendingApk == null) {
                            String stageProblem = downloadAndStage(apkUrl);
                            if (stageProblem != null) {
                                clearPendingAndCleanup(true);
                                adapter.onUpdateStatus(stageProblem);
                                return;
                            }
                        }
                        handedOffToUi = revalidateAndLaunchLocked();
                    } catch (Exception e) {
                        clearPendingAndCleanup(true);
                        adapter.onUpdateStatus(STATUS_DOWNLOAD_FAILED);
                    } finally {
                        if (!handedOffToUi) {
                            updateRunning.set(false);
                        }
                    }
                });
            } catch (RuntimeException e) {
                updateRunning.set(false);
                throw e;
            }
        }

        void onResumeIfPermitted() {
            if (pendingApk == null || !adapter.canRequestPackageInstalls()) {
                return;
            }
            if (!updateRunning.compareAndSet(false, true)) {
                return;
            }
            try {
                backgroundExecutor.execute(() -> {
                    boolean handedOffToUi = false;
                    try {
                        if (pendingApk != null && adapter.canRequestPackageInstalls()) {
                            handedOffToUi = revalidateAndLaunchLocked();
                        }
                    } catch (Exception e) {
                        clearPendingAndCleanup(true);
                        adapter.onUpdateStatus(STATUS_INSTALL_FAILED);
                    } finally {
                        if (!handedOffToUi) {
                            updateRunning.set(false);
                        }
                    }
                });
            } catch (RuntimeException e) {
                updateRunning.set(false);
                throw e;
            }
        }

        void clearPendingAndCleanup(boolean deleteTargetApk) {
            pendingApk = null;
            cleanupUpdateFiles(adapter.expectedApkFile(), deleteTargetApk);
        }

        private String downloadAndStage(String apkUrl) throws IOException {
            File target = adapter.expectedApkFile();
            if (target == null) {
                throw new IOException("No private cache storage");
            }
            File dir = target.getParentFile();
            if (dir == null || (!dir.isDirectory() && !dir.mkdirs())) {
                throw new IOException("Cannot create private update cache folder");
            }
            cleanupUpdateFiles(target, true);

            File stage = new File(dir, STAGE_APK_NAME);
            boolean stagedMoved = false;
            try {
                adapter.downloadToStageFile(apkUrl, stage);
                String problem = verifyApkArchive(stage, adapter.sdkInt(), adapter.maxApkBytes(), adapter);
                if (problem != null) {
                    return problem;
                }
                if (target.exists() && !target.delete()) {
                    throw new IOException("Cannot replace previous staged APK");
                }
                if (!stage.renameTo(target)) {
                    throw new IOException("Cannot finalize staged APK");
                }
                stagedMoved = true;
                byte[] pinnedSha256 = sha256OfFile(target, adapter.maxApkBytes());
                pendingApk = new PendingApk(target, pinnedSha256);
                return null;
            } catch (NoSuchAlgorithmException e) {
                throw new IOException("SHA-256 unavailable", e);
            } finally {
                if (!stagedMoved && stage.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    stage.delete();
                }
            }
        }

        private boolean revalidateAndLaunchLocked() {
            final PendingApk snapshot = pendingApk;
            if (snapshot == null) {
                return false;
            }
            String problem = revalidatePendingApk(
                    snapshot,
                    adapter.expectedApkFile(),
                    adapter.sdkInt(),
                    adapter.maxApkBytes(),
                    adapter);
            if (problem != null) {
                clearPendingAndCleanup(true);
                adapter.onUpdateStatus(problem);
                return false;
            }

            if (!adapter.canRequestPackageInstalls()) {
                adapter.runUiAction(adapter::openUnknownSourcesSettingsUi, ok -> {
                    try {
                        if (ok) {
                            adapter.onUpdateStatus(STATUS_PERMISSION);
                        } else {
                            clearPendingAndCleanup(true);
                            adapter.onUpdateStatus(STATUS_INSTALL_FAILED);
                        }
                    } finally {
                        updateRunning.set(false);
                    }
                });
                return true;
            }

            if (adapter.usesUiThreadInstallerLaunch()) {
                // Clear pending state on handoff; keep verified target file in cache/update/ so UpdateApkProvider can serve it
                pendingApk = null;
                final File verifiedFile = snapshot.apkFile;
                adapter.runUiAction(() -> adapter.launchInstallerUi(verifiedFile), ok -> {
                    try {
                        if (ok) {
                            adapter.onUpdateStatus(STATUS_INSTALLING);
                        } else {
                            clearPendingAndCleanup(true);
                            adapter.onUpdateStatus(STATUS_INSTALL_FAILED);
                        }
                    } finally {
                        updateRunning.set(false);
                    }
                });
                return true;
            }

            // API 21-23 worker-thread PackageInstaller.Session launch: clear pending state and delete staged file once streamed
            pendingApk = null;
            boolean ok = false;
            try {
                ok = adapter.launchInstallerOnWorker(snapshot.apkFile, snapshot.expectedSha256());
            } catch (Exception ignored) {
                ok = false;
            } finally {
                clearPendingAndCleanup(true);
            }
            adapter.onUpdateStatus(ok ? STATUS_INSTALLING : STATUS_INSTALL_FAILED);
            return false;
        }
    }
}
