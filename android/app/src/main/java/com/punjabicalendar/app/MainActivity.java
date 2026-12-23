package com.punjabicalendar.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.graphics.Color;
import android.media.MediaScannerConnection;
import android.app.NotificationManager;
import android.appwidget.AppWidgetManager;
import android.content.ComponentName;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.print.PageRange;
import android.print.PrintAttributes;
import android.print.PrintDocumentAdapter;
import android.print.PrintManager;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Base64;
import android.view.Window;
import android.webkit.DownloadListener;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MainActivity extends Activity {
    private WebView webView;
    private static final String VERSION_JSON_URL = "https://inderjitsd37-lgtm.github.io/punjabi-calendar/version.json";
    private static final String GITHUB_RELEASE_API = "https://api.github.com/repos/inderjitsd37-lgtm/punjabi-calendar/releases/latest";
    private static final String HUKAM_BANIDB_URL = "https://api.banidb.com/v2/hukamnamas/today";
    private static final String HUKAM_FALLBACK_URL = "https://api.gurbaninow.com/v2/hukamnama/today";
    private static final int MAX_HTTP_CHARS = 65536;
    private static final int MAX_HUKAM_CHARS = 320 * 1024;
    private final AtomicBoolean hukamRunning = new AtomicBoolean(false);
    private static final int MAX_IMAGE_BYTES = 10 * 1024 * 1024;
    private static final byte[] PNG_MAGIC = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};
    private static final int REQ_WRITE_STORAGE = 4201;

    // In-app update (APK is downloaded here instead of sending the user to Chrome)
    private static final String APK_URL_PREFIX = "https://github.com/inderjitsd37-lgtm/punjabi-calendar/releases/";
    private static final long MAX_APK_BYTES = 50L * 1024L * 1024L;
    private static final long STALE_UPDATE_APK_AGE_MS = 30L * 60L * 1000L;
    private final UpdateInstallReceiver.FailureListener sessionFailureListener =
            () -> jsUpdateStatus(ApkUpdateValidator.STATUS_INSTALL_FAILED);
    private final ApkUpdateValidator.Coordinator updateCoordinator =
            new ApkUpdateValidator.Coordinator(
                    new ActivityUpdatePlatformAdapter(),
                    command -> new Thread(command, "pc-apk-updater").start());

    // Live Update: the newest index.html from this app's own GitHub Pages site, used without a new APK
    private static final String WEB_INDEX_URL = "https://inderjitsd37-lgtm.github.io/punjabi-calendar/index.html";
    private static final String WEB_INDEX_SIG_URL = "https://inderjitsd37-lgtm.github.io/punjabi-calendar/index.html.sig";
    /** Public half of the Live Update signing key (ECDSA P-256). The private half never leaves the maintainer's phone. */
    private static final String LIVE_PUBLIC_KEY_B64 =
            "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE8B/r51w1Yh7ytQobqOrwIMY4sdtKfO0pqN7J6AO9M+hsHjDyDi5JzI97gc1T++pG/nAvxrYzpmfBcBdLNdvy8A==";
    private static final String ASSET_INDEX_URL = "file:///android_asset/www/index.html";
    private static final int MAX_LIVE_HTML_CHARS = 4 * 1024 * 1024;
    private static final long LIVE_CHECK_EVERY_MS = 6L * 60L * 60L * 1000L;
    private static final Pattern APP_BUILD_RE = Pattern.compile("const APP_BUILD = \"(\\d+)\"");
    private static final Pattern MIN_NATIVE_RE = Pattern.compile("<meta name=\"min-native-build\" content=\"(\\d+)\"");
    private boolean runningLive = false;
    private int runningWebBuild = 0;
    private volatile boolean liveCheckRunning = false;

    private static final int REQ_NOTIF = 4202;
    private static final int REQ_WRITE_TEXT = 4203;
    private static final int REQ_PICK_FILE = 4204;
    /** Longest backup text the app saves, in characters (BACKUP_MAX_CHARS in index.html). */
    private static final int MAX_BACKUP_CHARS = 2 * 1024 * 1024;
    /** Largest backup file read, in bytes: a Gurmukhi letter takes 3 bytes in UTF-8. */
    private static final int MAX_PICKED_BYTES = 3 * MAX_BACKUP_CHARS;
    // Backup file waiting for the storage permission answer (Android 6-9 only)
    private String pendingTextName;
    private String pendingTextContent;

    // Poster waiting for the storage permission answer (Android 6-9 only)
    private byte[] pendingSaveBytes;
    private String pendingSaveName;

    private byte[] decodeValidPng(String base64Png) {
        if (base64Png == null || base64Png.length() > (MAX_IMAGE_BYTES * 4 / 3) + 256) {
            throw new IllegalArgumentException("Image too large");
        }
        String pure = base64Png.contains(",")
                ? base64Png.substring(base64Png.indexOf(",") + 1)
                : base64Png;
        byte[] bytes = Base64.decode(pure, Base64.DEFAULT);
        if (!isValidPngBytes(bytes)) {
            throw new IllegalArgumentException("Invalid PNG data");
        }
        return bytes;
    }

    private void notifySaveResult(final boolean ok, final String reason) {
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript("window.__onNativeSaveResult && window.__onNativeSaveResult("
                        + ok + ", " + JSONObject.quote(reason == null ? "" : reason) + ");", null);
            }
        });
    }

    @SuppressWarnings("deprecation")
    private boolean writePngToGallery(byte[] bytes, String safeName) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Images.Media.DISPLAY_NAME, safeName);
                cv.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
                cv.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/PunjabiCalendar");
                ContentResolver cr = getContentResolver();
                Uri uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
                if (uri == null) return false;
                try (OutputStream os = cr.openOutputStream(uri)) {
                    if (os == null) throw new java.io.IOException("No output stream");
                    os.write(bytes);
                    os.flush();
                    return true;
                } catch (Exception e) {
                    try {
                        cr.delete(uri, null, null);
                    } catch (Exception ignored) {
                    }
                    return false;
                }
            } else {
                File picDir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "PunjabiCalendar");
                if (!picDir.exists() && !picDir.mkdirs()) return false;
                File f = new File(picDir, safeName);
                try (FileOutputStream fos = new FileOutputStream(f)) {
                    fos.write(bytes);
                    fos.flush();
                }
                // Make the poster show up in the Gallery right away on older Android
                MediaScannerConnection.scanFile(getApplicationContext(),
                        new String[]{f.getAbsolutePath()}, new String[]{"image/png"}, null);
                return true;
            }
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * True when the link's path could lead somewhere other than it seems: "." / ".." parts, encoded
     * dots, slashes or back-slashes, a user name or a port. Such links are refused, so the path that
     * is checked is exactly the path that gets opened (e.g. ".../punjabi-calendar/../../other/x").
     */
    static boolean hasTrickyPath(String rawUrl) {
        if (rawUrl == null) return true;
        try {
            java.net.URI u = new java.net.URI(rawUrl);
            String path = u.getRawPath();
            if (path == null || u.getRawUserInfo() != null || u.getPort() != -1) return true;
            String lower = path.toLowerCase(Locale.ROOT);
            if (lower.contains("%2e") || lower.contains("%2f") || lower.contains("%5c") || lower.contains("\\")) return true;
            for (String seg : path.split("/", -1)) {
                if (seg.equals(".") || seg.equals("..")) return true;
            }
            return false;
        } catch (Exception e) {
            return true; // not a well-formed link (back-slashes, spaces, …)
        }
    }

    private boolean isTrustedHttpsUrl(String rawUrl) {
        if (rawUrl == null || !rawUrl.startsWith("https://") || hasTrickyPath(rawUrl)) return false;
        try {
            Uri uri = Uri.parse(rawUrl);
            if (!"https".equalsIgnoreCase(uri.getScheme())) return false;
            String host = uri.getHost();
            String path = uri.getPath();
            if (host == null) return false;
            if ("github.com".equalsIgnoreCase(host)) {
                return path != null && (path.equals("/inderjitsd37-lgtm/punjabi-calendar")
                        || path.startsWith("/inderjitsd37-lgtm/punjabi-calendar/"));
            }
            if ("inderjitsd37-lgtm.github.io".equalsIgnoreCase(host)) {
                return path != null && (path.equals("/punjabi-calendar")
                        || path.startsWith("/punjabi-calendar/"));
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private static final Pattern GCAL_CID_RE = Pattern.compile(
            "webcal://inderjitsd37-lgtm\\.github\\.io/punjabi-calendar/calendar/punjabi-calendar-(en|pa)(-full)?\\.ics");

    /**
     * Our own GitHub links plus exactly the Hukamnama (SGPC) and Google Calendar links the app opens.
     * Nothing else (no free query strings), so a bad page cannot smuggle the user's notes out in a link.
     */
    private boolean isAllowedExternalUrl(String rawUrl) {
        if (rawUrl == null || !rawUrl.startsWith("https://") || hasTrickyPath(rawUrl)) return false;
        try {
            Uri uri = Uri.parse(rawUrl);
            String host = uri.getHost();
            if (!"https".equalsIgnoreCase(uri.getScheme()) || host == null) return false;
            if (uri.getEncodedFragment() != null) return false;
            host = host.toLowerCase(Locale.ROOT);
            String path = uri.getPath() == null ? "" : uri.getPath();
            String query = uri.getEncodedQuery();
            if (isTrustedHttpsUrl(rawUrl)) return query == null;
            if (host.equals("hs.sgpc.net") || host.equals("sgpc.net") || host.equals("www.sgpc.net")) {
                return query == null && (path.isEmpty() || path.equals("/"));
            }
            if (host.equals("calendar.google.com")) {
                if (!path.equals("/calendar/render")) return false;
                java.util.Set<String> names = uri.getQueryParameterNames();
                if (names.size() != 1 || !names.contains("cid")) return false;
                java.util.List<String> cids = uri.getQueryParameters("cid");
                return cids.size() == 1 && GCAL_CID_RE.matcher(cids.get(0)).matches();
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /** Files the page may load: its own folder inside the APK, plus in-memory data/blob images. */
    private static boolean isLocalPageResource(Uri uri) {
        if (uri == null || uri.getScheme() == null) return false;
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        if (scheme.equals("data") || scheme.equals("blob") || scheme.equals("about")) return true;
        if (!scheme.equals("file")) return false;
        String path = uri.getPath();
        return path != null && path.startsWith("/android_asset/www/") && !path.contains("..");
    }

    private static WebResourceResponse blockedResponse() {
        return new WebResourceResponse("text/plain", "UTF-8", 403, "Blocked",
                new java.util.HashMap<>(), new ByteArrayInputStream(new byte[0]));
    }

    /** Page links: the app's own files stay in the WebView, allowed sites open outside, the rest is dropped. */
    private boolean handleNavigation(Uri uri) {
        String urlStr = uri != null ? uri.toString() : "";
        if (urlStr.startsWith("file:///android_asset/www/") && !urlStr.contains("..")) {
            return false;
        }
        if (isAllowedExternalUrl(urlStr)) {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, uri));
            } catch (Exception ignored) {
            }
        }
        return true;
    }

    private boolean isValidPngBytes(byte[] bytes) {
        if (bytes == null || bytes.length < PNG_MAGIC.length || bytes.length > MAX_IMAGE_BYTES) return false;
        for (int i = 0; i < PNG_MAGIC.length; i++) {
            if (bytes[i] != PNG_MAGIC[i]) return false;
        }
        return true;
    }

    private void cleanupOldSharedCards(File dir) {
        try {
            File[] files = dir.listFiles();
            if (files == null) return;
            long cutoff = System.currentTimeMillis() - (10L * 60L * 1000L);
            for (File f : files) {
                if (f.isFile() && f.lastModified() < cutoff) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
        } catch (Exception ignored) {
        }
    }

    private String httpGet(String urlStr) {
        return httpGetLimited(urlStr, MAX_HTTP_CHARS, "application/json");
    }

    private String httpGetLimited(String urlStr, int maxChars, String accept) {
        if (urlStr == null || !urlStr.startsWith("https://")) return null;
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr + (urlStr.contains("?") ? "&" : "?") + "t=" + System.currentTimeMillis());
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(7000);
            conn.setReadTimeout(7000);
            conn.setRequestProperty("Accept", accept);
            conn.setRequestProperty("User-Agent", "PunjabiCalendar-Android");
            if (conn.getResponseCode() != 200) return null;
            BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            char[] buf = new char[8192];
            int n;
            while ((n = br.read(buf)) != -1) {
                if (sb.length() + n > maxChars) {
                    br.close();
                    return null;
                }
                sb.append(buf, 0, n);
            }
            br.close();
            return sb.toString();
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private String sanitizeFileName(String raw) {
        String clean = (raw == null ? "punjabi-calendar-card.png" : raw)
                .replaceAll("[^a-zA-Z0-9._-]", "_")
                .replaceAll("\\.{2,}", "_")
                .replaceAll("^\\.+", "");
        if (clean.isEmpty() || clean.equals(".png")) clean = "punjabi-calendar-card.png";
        if (!clean.endsWith(".png")) clean += ".png";
        return clean;
    }

    // ---- In-app update: download the release APK inside the app, then open Android's installer ----

    private void jsCall(final String js) {
        runOnUiThread(() -> {
            if (webView != null) webView.evaluateJavascript(js, null);
        });
    }

    private void jsUpdateStatus(String status) {
        jsCall("window.__onNativeUpdateStatus && window.__onNativeUpdateStatus(" + JSONObject.quote(status) + ");");
    }

    /** Only https on github.com (the release link) or GitHub's download CDN (where it redirects). */
    private static boolean isTrustedApkLocation(URL u) {
        if (u == null || !"https".equalsIgnoreCase(u.getProtocol()) || u.getHost() == null) return false;
        String host = u.getHost().toLowerCase(Locale.ROOT);
        return host.equals("github.com") || host.endsWith(".githubusercontent.com");
    }

    private void downloadUpdateApkToStage(String apkUrl, File stageTarget) throws IOException {
        if (stageTarget == null) throw new IOException("No storage");
        File dir = stageTarget.getParentFile();
        if (dir == null || (!dir.isDirectory() && !dir.mkdirs())) throw new IOException("Cannot create update folder");
        File part = new File(dir, ApkUpdateValidator.PART_APK_NAME);
        //noinspection ResultOfMethodCallIgnored
        part.delete();
        //noinspection ResultOfMethodCallIgnored
        stageTarget.delete();

        URL url = new URL(apkUrl);
        HttpURLConnection conn = null;
        boolean renamed = false;
        try {
            // Follow redirects by hand so every hop stays on GitHub over HTTPS
            for (int hop = 0; ; hop++) {
                if (hop > 5 || !isTrustedApkLocation(url)) throw new IOException("Untrusted download location");
                conn = (HttpURLConnection) url.openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(30000);
                conn.setRequestProperty("User-Agent", "PunjabiCalendar-Android");
                int code = conn.getResponseCode();
                if (code >= 300 && code < 400) {
                    String location = conn.getHeaderField("Location");
                    conn.disconnect();
                    conn = null;
                    if (location == null) throw new IOException("Redirect without location");
                    url = new URL(url, location);
                    continue;
                }
                if (code != 200) throw new IOException("HTTP " + code);
                break;
            }
            long total = conn.getContentLength();
            if (total > MAX_APK_BYTES) throw new IOException("APK too large");
            try (InputStream in = conn.getInputStream(); FileOutputStream out = new FileOutputStream(part)) {
                byte[] buf = new byte[16384];
                long done = 0;
                int lastPct = -1;
                int n;
                while ((n = in.read(buf)) != -1) {
                    done += n;
                    if (done > MAX_APK_BYTES) throw new IOException("APK too large");
                    out.write(buf, 0, n);
                    if (total > 0) {
                        int pct = (int) Math.min(100, done * 100 / total);
                        if (pct >= lastPct + 5 || pct == 100) {
                            lastPct = pct;
                            jsCall("window.__onNativeUpdateProgress && window.__onNativeUpdateProgress(" + pct + ");");
                        }
                    }
                }
                out.getFD().sync();
            }
            if (!part.renameTo(stageTarget)) {
                throw new IOException("Cannot finish download");
            }
            renamed = true;
        } finally {
            if (conn != null) conn.disconnect();
            if (!renamed && part.exists()) {
                //noinspection ResultOfMethodCallIgnored
                part.delete();
            }
        }
    }

    private static byte[][] signaturesToRawBytes(Signature[] signatures) {
        if (signatures == null) return null;
        byte[][] out = new byte[signatures.length][];
        for (int i = 0; i < signatures.length; i++) {
            Signature sig = signatures[i];
            if (sig == null) return null;
            out[i] = sig.toByteArray();
        }
        return out;
    }

    private void abandonStaleInstallerSessions(PackageInstaller installer) {
        try {
            List<PackageInstaller.SessionInfo> sessions = installer.getMySessions();
            if (sessions == null) return;
            for (PackageInstaller.SessionInfo info : sessions) {
                if (info != null) {
                    try {
                        installer.abandonSession(info.getSessionId());
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    private boolean commitPackageInstallerSession(File verifiedApk, byte[] expectedSha256) throws Exception {
        if (verifiedApk == null || !verifiedApk.isFile() || expectedSha256 == null) {
            return false;
        }
        long sizeBytes = verifiedApk.length();
        if (sizeBytes <= 0L || sizeBytes > MAX_APK_BYTES) {
            return false;
        }
        PackageInstaller installer = getPackageManager().getPackageInstaller();
        abandonStaleInstallerSessions(installer);

        PackageInstaller.SessionParams params =
                new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(getPackageName());
        params.setSize(sizeBytes);

        int sessionId = installer.createSession(params);
        PackageInstaller.Session session = null;
        boolean committed = false;
        try {
            session = installer.openSession(sessionId);
            MessageDigest streamDigest = MessageDigest.getInstance("SHA-256");
            long written = 0L;
            try (InputStream in = new FileInputStream(verifiedApk);
                 OutputStream out = session.openWrite(UpdateApkProvider.APK_NAME, 0, sizeBytes)) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) != -1) {
                    written += n;
                    if (written > sizeBytes) {
                        throw new IOException("APK size changed during session write");
                    }
                    streamDigest.update(buf, 0, n);
                    out.write(buf, 0, n);
                }
                if (written != sizeBytes) {
                    throw new IOException("Incomplete APK session write");
                }
                session.fsync(out);
            }
            if (!MessageDigest.isEqual(expectedSha256, streamDigest.digest())) {
                throw new SecurityException("Staged APK digest mismatch during session stream");
            }
            PendingIntent callbackPi = UpdateInstallReceiver.createCommitPendingIntent(this, sessionId);
            session.commit(callbackPi.getIntentSender());
            committed = true;
            return true;
        } finally {
            if (session != null) {
                if (!committed) {
                    try {
                        session.abandon();
                    } catch (Exception ignored) {
                    }
                }
                try {
                    session.close();
                } catch (Exception ignored) {
                }
            }
            if (!committed) {
                try {
                    installer.abandonSession(sessionId);
                } catch (Exception ignored) {
                }
            }
        }
    }

    private final class ActivityUpdatePlatformAdapter implements ApkUpdateValidator.PlatformAdapter {
        @Override
        public int sdkInt() {
            return Build.VERSION.SDK_INT;
        }

        @Override
        public long maxApkBytes() {
            return MAX_APK_BYTES;
        }

        @Override
        public File expectedApkFile() {
            return UpdateApkProvider.apkFile(MainActivity.this);
        }

        @Override
        public void downloadToStageFile(String apkUrl, File stageFile) throws IOException {
            downloadUpdateApkToStage(apkUrl, stageFile);
        }

        @SuppressWarnings("deprecation")
        @Override
        public ApkUpdateValidator.ArchiveMetadata readArchiveMetadata(File apkFile) {
            PackageInfo info = getPackageManager().getPackageArchiveInfo(apkFile.getAbsolutePath(), 0);
            if (info == null || info.packageName == null) {
                return null;
            }
            long vc = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ? info.getLongVersionCode() : info.versionCode;
            return new ApkUpdateValidator.ArchiveMetadata(info.packageName, vc);
        }

        @SuppressWarnings("deprecation")
        @Override
        public ApkUpdateValidator.InstalledAppIdentity readInstalledIdentity()
                throws PackageManager.NameNotFoundException {
            PackageManager pm = getPackageManager();
            String pkg = getPackageName();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageInfo pi = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES);
                if (pi == null || pi.signingInfo == null) {
                    return null;
                }
                SigningInfo si = pi.signingInfo;
                List<byte[]> signers = ApkUpdateValidator.extractInstalledSignerBytesApi28(
                        si.hasMultipleSigners(),
                        signaturesToRawBytes(si.getApkContentsSigners()));
                if (signers == null) {
                    return null;
                }
                return new ApkUpdateValidator.InstalledAppIdentity(pkg, pi.getLongVersionCode(), signers);
            }
            PackageInfo pi = pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES);
            if (pi == null) {
                return null;
            }
            List<byte[]> signers = ApkUpdateValidator.extractInstalledSignerBytesLegacy(
                    signaturesToRawBytes(pi.signatures));
            if (signers == null) {
                return null;
            }
            return new ApkUpdateValidator.InstalledAppIdentity(pkg, pi.versionCode, signers);
        }

        /** API 21-23: GET_SIGNATURES makes the platform verify v1 with the same parser its installer uses. */
        @SuppressWarnings("deprecation")
        @Override
        public List<byte[]> readArchiveV1Signers(File apkFile) {
            PackageInfo info = getPackageManager().getPackageArchiveInfo(
                    apkFile.getAbsolutePath(), PackageManager.GET_SIGNATURES);
            if (info == null || !getPackageName().equals(info.packageName)) {
                return null;
            }
            return ApkUpdateValidator.extractInstalledSignerBytesLegacy(signaturesToRawBytes(info.signatures));
        }

        @Override
        public boolean canRequestPackageInstalls() {
            return Build.VERSION.SDK_INT < Build.VERSION_CODES.O
                    || getPackageManager().canRequestPackageInstalls();
        }

        @Override
        public void runUiAction(ApkUpdateValidator.UiAction action, ApkUpdateValidator.BoolCallback callback) {
            runOnUiThread(() -> {
                boolean ok = false;
                try {
                    ok = action.run();
                } catch (Exception ignored) {
                    ok = false;
                }
                callback.onResult(ok);
            });
        }

        @Override
        public boolean openUnknownSourcesSettingsUi() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startActivity(new Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getPackageName())));
                return true;
            }
            return false;
        }

        @Override
        public boolean usesUiThreadInstallerLaunch() {
            return Build.VERSION.SDK_INT >= Build.VERSION_CODES.N;
        }

        @Override
        public boolean launchInstallerUi(File verifiedApk) {
            if (verifiedApk == null || !verifiedApk.isFile()) {
                return false;
            }
            Uri uri = UpdateApkProvider.uriFor(MainActivity.this);
            Intent install = new Intent(Intent.ACTION_VIEW);
            install.setDataAndType(uri, "application/vnd.android.package-archive");
            install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(install);
            return true;
        }

        @Override
        public boolean launchInstallerOnWorker(File verifiedApk, byte[] expectedSha256) throws Exception {
            return commitPackageInstallerSession(verifiedApk, expectedSha256);
        }

        @Override
        public void onUpdateStatus(String status) {
            jsUpdateStatus(status);
        }
    }

    // ---- Versions ----
    @SuppressWarnings("deprecation")
    private int nativeBuild() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            return Build.VERSION.SDK_INT >= 28 ? (int) pi.getLongVersionCode() : pi.versionCode;
        } catch (Exception e) {
            return 0;
        }
    }

    private String nativeVersion() {
        try {
            String v = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            return v == null ? "" : v;
        } catch (Exception e) {
            return "";
        }
    }

    private SharedPreferences livePrefs() {
        return getSharedPreferences("pc_live", Context.MODE_PRIVATE);
    }

    private SharedPreferences hukamPrefs() {
        return getSharedPreferences("pc_hukam", Context.MODE_PRIVATE);
    }

    private static int matchInt(Pattern p, String text) {
        if (text == null) return -1;
        Matcher m = p.matcher(text);
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    /**
     * APP_BUILD of the page inside the APK (read once per install). Keyed on the install time too, so an APK
     * reinstalled with the same versionCode (a test build) is read again instead of using the old number.
     */
    private int bundledWebBuild() {
        SharedPreferences p = livePrefs();
        int vc = nativeBuild();
        long installedAt = apkUpdateTime();
        if (p.getInt("bundled_vc", -1) == vc && p.getLong("bundled_at", -1L) == installedAt
                && p.getInt("bundled_build", -1) > 0) return p.getInt("bundled_build", 0);
        int build = 0;
        try (InputStream in = getAssets().open("www/index.html")) {
            build = Math.max(0, matchInt(APP_BUILD_RE, readAllUtf8(in, MAX_LIVE_HTML_CHARS)));
        } catch (Exception ignored) {
        }
        p.edit().putInt("bundled_vc", vc).putLong("bundled_at", installedAt).putInt("bundled_build", build).apply();
        return build;
    }

    private long apkUpdateTime() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).lastUpdateTime;
        } catch (Exception e) {
            return 0L;
        }
    }

    private static String readAllUtf8(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) != -1) {
            if (bos.size() + n > maxBytes) throw new IOException("Too large");
            bos.write(buf, 0, n);
        }
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private File liveFile() {
        return new File(new File(getFilesDir(), "live"), "index.html");
    }

    /** The downloaded page must be a complete page of this app, for exactly the expected build. */
    private boolean isValidLivePage(String html, int expectedBuild) {
        if (html == null || html.length() < 1000 || html.length() > MAX_LIVE_HTML_CHARS) return false;
        String head = html.substring(0, Math.min(64, html.length())).trim().toLowerCase(Locale.ROOT);
        if (head.startsWith("﻿")) head = head.substring(1);
        if (!head.startsWith("<!doctype html")) return false;
        if (!html.trim().endsWith("</html>")) return false;
        if (matchInt(APP_BUILD_RE, html) != expectedBuild) return false;
        int minNative = matchInt(MIN_NATIVE_RE, html);
        return minNative > 0 && minNative <= nativeBuild();
    }

    /** True only when sigB64 is the maintainer's signature over exactly these page bytes. */
    static boolean isSignedLivePage(String html, String sigB64) {
        if (html == null || sigB64 == null) return false;
        try {
            byte[] keyBytes = Base64.decode(LIVE_PUBLIC_KEY_B64, Base64.DEFAULT);
            java.security.PublicKey key = java.security.KeyFactory.getInstance("EC")
                    .generatePublic(new java.security.spec.X509EncodedKeySpec(keyBytes));
            java.security.Signature sig = java.security.Signature.getInstance("SHA256withECDSA");
            sig.initVerify(key);
            sig.update(html.getBytes(StandardCharsets.UTF_8));
            return sig.verify(Base64.decode(sigB64.trim(), Base64.DEFAULT));
        } catch (Exception e) {
            return false;
        }
    }

    private File liveSigFile() {
        return new File(new File(getFilesDir(), "live"), "index.html.sig");
    }

    private static String readSmallFile(File f) {
        try (InputStream in = new java.io.FileInputStream(f)) {
            return readAllUtf8(in, 4096);
        } catch (Exception e) {
            return null;
        }
    }

    /** Loads the Live Update page when there is a good, newer one; otherwise the page inside the APK. */
    private void loadAppPage() {
        SharedPreferences p = livePrefs();
        int bundled = bundledWebBuild();
        File live = liveFile();
        int liveBuild = p.getInt("live_build", 0);
        int pending = p.getInt("live_pending_boot", 0);
        if (pending != 0) {
            // The last Live Update start never reported "ready": try once more, then give up on that build
            int fails = p.getInt("live_fail_count", 0) + 1;
            SharedPreferences.Editor ed = p.edit().remove("live_pending_boot").putInt("live_fail_count", fails);
            if (fails >= 2) {
                ed.putInt("live_bad_build", pending).remove("live_build").putInt("live_fail_count", 0);
                //noinspection ResultOfMethodCallIgnored
                live.delete();
                //noinspection ResultOfMethodCallIgnored
                liveSigFile().delete();
                liveBuild = 0;
            }
            ed.apply();
        }
        boolean enabled = p.getBoolean("live_enabled", true);
        if (enabled && liveBuild > bundled && live.isFile()) {
            try (InputStream in = new java.io.FileInputStream(live)) {
                String html = readAllUtf8(in, MAX_LIVE_HTML_CHARS);
                if (isValidLivePage(html, liveBuild) && isSignedLivePage(html, readSmallFile(liveSigFile()))) {
                    p.edit().putInt("live_pending_boot", liveBuild).apply();
                    runningLive = true;
                    runningWebBuild = liveBuild;
                    // Same base URL as the built-in page, so saved notes/settings (localStorage) stay the same
                    webView.loadDataWithBaseURL(ASSET_INDEX_URL, html, "text/html", "UTF-8", null);
                    return;
                }
            } catch (Exception ignored) {
            }
        }
        if (liveBuild > 0 && liveBuild <= bundled) {
            // The APK itself is now as new as the downloaded page: drop the old download
            //noinspection ResultOfMethodCallIgnored
            live.delete();
            //noinspection ResultOfMethodCallIgnored
            liveSigFile().delete();
            p.edit().remove("live_build").remove("live_version").apply();
        }
        runningLive = false;
        runningWebBuild = bundled;
        webView.loadUrl(ASSET_INDEX_URL);
    }

    private void jsLiveStatus(String status, String version) {
        jsCall("window.__onLiveUpdateStatus && window.__onLiveUpdateStatus(" + JSONObject.quote(status) + ", "
                + JSONObject.quote(version == null ? "" : version) + ");");
    }

    /** Checks version.json and downloads the newer page in the background (used next start or on "Apply"). */
    private void checkLiveUpdate(final boolean manual) {
        final SharedPreferences p = livePrefs();
        if (!p.getBoolean("live_enabled", true)) {
            if (manual) jsLiveStatus("disabled", null);
            return;
        }
        if (liveCheckRunning) return;
        liveCheckRunning = true;
        new Thread(() -> {
            String status = "failed";
            String version = "";
            try {
                String vj = httpGet(VERSION_JSON_URL);
                if (vj != null) {
                    JSONObject o = new JSONObject(vj);
                    int webBuild = o.optInt("webBuild", o.optInt("build", 0));
                    version = o.optString("webVersion", o.optString("version", ""));
                    int minNative = o.optInt("minNativeBuild", 1);
                    int have = Math.max(Math.max(bundledWebBuild(), runningWebBuild), p.getInt("live_build", 0));
                    if (webBuild <= have || webBuild == p.getInt("live_bad_build", -1)) {
                        status = p.getInt("live_build", 0) > runningWebBuild ? "ready" : "none";
                        if (status.equals("ready")) version = p.getString("live_version", version);
                    } else if (minNative > nativeBuild()) {
                        status = "needs_apk";
                    } else {
                        String html = httpGetLimited(WEB_INDEX_URL, MAX_LIVE_HTML_CHARS, "text/html");
                        String sigB64 = isValidLivePage(html, webBuild)
                                ? httpGetLimited(WEB_INDEX_SIG_URL, 4096, "text/plain") : null;
                        if (isSignedLivePage(html, sigB64)) {
                            File target = liveFile();
                            File sigTarget = liveSigFile();
                            File dir = target.getParentFile();
                            if (dir != null && (dir.isDirectory() || dir.mkdirs())) {
                                File tmp = new File(dir, "index.html.tmp");
                                File sigTmp = new File(dir, "index.html.sig.tmp");
                                try (FileOutputStream out = new FileOutputStream(tmp)) {
                                    out.write(html.getBytes(StandardCharsets.UTF_8));
                                }
                                try (FileOutputStream out = new FileOutputStream(sigTmp)) {
                                    out.write(sigB64.trim().getBytes(StandardCharsets.UTF_8));
                                }
                                // Drop the old build first so a half-finished swap can never pair a page with the wrong signature
                                p.edit().remove("live_build").apply();
                                if (sigTmp.renameTo(sigTarget) && tmp.renameTo(target)) {
                                    p.edit().putInt("live_build", webBuild).putString("live_version", version)
                                            .putInt("live_fail_count", 0).apply();
                                    status = "ready";
                                }
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
                status = "failed";
            } finally {
                p.edit().putLong("live_last_check", System.currentTimeMillis()).apply();
                liveCheckRunning = false;
            }
            if (manual || "ready".equals(status)) jsLiveStatus(status, version);
        }).start();
    }

    // ---- Backup file: save to Downloads/PunjabiCalendar ----
    private void notifyTextSaveResult(boolean ok, String where) {
        jsCall("window.__onNativeTextSaveResult && window.__onNativeTextSaveResult(" + ok + ", "
                + JSONObject.quote(where == null ? "" : where) + ");");
    }

    private static String sanitizeJsonFileName(String raw) {
        String clean = (raw == null ? "" : raw).replaceAll("[^a-zA-Z0-9._-]", "_").replaceAll("\\.{2,}", "_").replaceAll("^\\.+", "");
        if (clean.isEmpty()) clean = "punjabi-calendar-backup.json";
        if (!clean.endsWith(".json")) clean += ".json";
        return clean;
    }

    @SuppressWarnings("deprecation")
    private boolean writeTextToDownloads(String name, String content) {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
                cv.put(MediaStore.Downloads.MIME_TYPE, "application/json");
                cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/PunjabiCalendar");
                ContentResolver cr = getContentResolver();
                Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri == null) return false;
                try (OutputStream os = cr.openOutputStream(uri)) {
                    if (os == null) throw new IOException("No output stream");
                    os.write(bytes);
                    return true;
                } catch (Exception e) {
                    try {
                        cr.delete(uri, null, null);
                    } catch (Exception ignored) {
                    }
                    return false;
                }
            }
            File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "PunjabiCalendar");
            if (!dir.exists() && !dir.mkdirs()) return false;
            File f = new File(dir, name);
            try (FileOutputStream fos = new FileOutputStream(f)) {
                fos.write(bytes);
            }
            MediaScannerConnection.scanFile(getApplicationContext(), new String[]{f.getAbsolutePath()}, new String[]{"application/json"}, null);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // ---- Notifications permission (Android 13+) ----
    private boolean notificationsAllowed() {
        return NativeStore.canNotify(this);
    }

    private void jsNotifPermission(boolean granted) {
        jsCall("window.__onNotifPermission && window.__onNotifPermission(" + granted + ");");
    }

    public class AndroidBridge {
        @JavascriptInterface
        public boolean isAndroidApk() {
            return true;
        }

        @JavascriptInterface
        public void setStatusBarColor(final String hex) {
            if (hex == null || !hex.startsWith("#")) return;
            runOnUiThread(() -> {
                try {
                    int col = Color.parseColor(hex);
                    Window w = getWindow();
                    w.setStatusBarColor(col);
                    boolean isLight = (Color.red(col) * 299 + Color.green(col) * 587 + Color.blue(col) * 114) / 1000 > 180;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        android.view.WindowInsetsController ctrl = w.getInsetsController();
                        if (ctrl != null) {
                            ctrl.setSystemBarsAppearance(
                                isLight ? android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS : 0,
                                android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            );
                        }
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        int flags = w.getDecorView().getSystemUiVisibility();
                        if (isLight) flags |= android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                        else flags &= ~android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                        w.getDecorView().setSystemUiVisibility(flags);
                    }
                } catch (Exception ignored) {
                }
            });
        }

        @JavascriptInterface
        public void openUrl(String url) {
            if (!isAllowedExternalUrl(url)) return;
            runOnUiThread(() -> {
                try {
                    Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                    startActivity(intent);
                } catch (Exception ignored) {
                }
            });
        }

        @JavascriptInterface
        public void shareImageToWhatsApp(final String base64Png, final String fileName, final String caption) {
            new Thread(() -> {
                try {
                    byte[] bytes = decodeValidPng(base64Png);
                    File dir = new File(getCacheDir(), "shared_cards");
                    if (!dir.exists()) dir.mkdirs();
                    cleanupOldSharedCards(dir);
                    String safeName = sanitizeFileName(fileName);
                    File outFile = new File(dir, safeName);
                    try (FileOutputStream fos = new FileOutputStream(outFile)) {
                        fos.write(bytes);
                        fos.flush();
                    }

                    final Uri contentUri = Uri.parse("content://" + getPackageName() + ".shareprovider/" + safeName);
                    runOnUiThread(() -> {
                        Intent intent = new Intent(Intent.ACTION_SEND);
                        intent.setType("image/png");
                        intent.putExtra(Intent.EXTRA_STREAM, contentUri);
                        if (caption != null && !caption.isEmpty()) {
                            intent.putExtra(Intent.EXTRA_TEXT, caption);
                        }
                        intent.setClipData(ClipData.newRawUri("", contentUri));
                        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);

                        // Try direct WhatsApp first, then WhatsApp Business, then system chooser
                        boolean launched = false;
                        for (String pkg : new String[]{"com.whatsapp", "com.whatsapp.w4b"}) {
                            try {
                                intent.setPackage(pkg);
                                grantUriPermission(pkg, contentUri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                                startActivity(intent);
                                launched = true;
                                break;
                            } catch (ActivityNotFoundException ignored) {
                            } catch (Exception ignored) {
                            }
                        }
                        if (!launched) {
                            try {
                                intent.setPackage(null);
                                startActivity(Intent.createChooser(intent, "Share Punjabi Calendar Card"));
                                launched = true;
                            } catch (Exception ignored) {
                            }
                        }
                        if (webView != null) {
                            webView.evaluateJavascript("window.__onNativeShareResult && window.__onNativeShareResult(" + launched + ");", null);
                        }
                    });
                } catch (Exception e) {
                    runOnUiThread(() -> {
                        if (webView != null) {
                            webView.evaluateJavascript("window.__onNativeShareResult && window.__onNativeShareResult(false);", null);
                        }
                    });
                }
            }).start();
        }

        @JavascriptInterface
        public void saveImagePng(final String base64Png, final String fileName) {
            new Thread(() -> {
                final byte[] bytes;
                final String safeName;
                try {
                    bytes = decodeValidPng(base64Png);
                    safeName = sanitizeFileName(fileName);
                } catch (Exception e) {
                    notifySaveResult(false, "invalid");
                    return;
                }

                // Android 6-9 need the storage permission at runtime before writing to Pictures/
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                        && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                        && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        != PackageManager.PERMISSION_GRANTED) {
                    synchronized (MainActivity.this) {
                        pendingSaveBytes = bytes;
                        pendingSaveName = safeName;
                    }
                    runOnUiThread(() -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_WRITE_STORAGE);
                        }
                    });
                    return;
                }

                notifySaveResult(writePngToGallery(bytes, safeName), null);
            }).start();
        }

        /** Downloads the update APK inside the app, then opens Android's install/update screen. */
        @JavascriptInterface
        public boolean downloadAndInstallUpdate(final String apkUrl) {
            if (apkUrl == null || !apkUrl.startsWith(APK_URL_PREFIX) || !apkUrl.endsWith(".apk")
                    || hasTrickyPath(apkUrl) || !isTrustedHttpsUrl(apkUrl)) return false;
            updateCoordinator.startDownloadOrRetry(apkUrl);
            return true;
        }

        @JavascriptInterface
        public void checkForUpdate(final boolean manual) {
            new Thread(() -> {
                String payload = httpGet(VERSION_JSON_URL);
                String source = "version_json";
                if (payload == null) {
                    payload = httpGet(GITHUB_RELEASE_API);
                    source = "github_api";
                }
                final String finalPayload = payload;
                final String finalSource = source;
                runOnUiThread(() -> {
                    if (webView == null) return;
                    String quotedPayload = finalPayload == null ? "null" : JSONObject.quote(finalPayload);
                    String js = "window.__onNativeUpdateResult && window.__onNativeUpdateResult(" + quotedPayload + ", " + JSONObject.quote(finalSource) + ", " + manual + ");";
                    webView.evaluateJavascript(js, null);
                });
            }).start();
        }

        // ---------------- v1.5 ----------------

        @JavascriptInterface
        public int getNativeBuild() {
            return nativeBuild();
        }

        @JavascriptInterface
        public String getNativeVersion() {
            return nativeVersion();
        }

        /** Reminder + widget data from the page (400 days, already in the chosen language). */
        @JavascriptInterface
        public void syncNativeData(final String json) {
            final Context app = getApplicationContext();
            new Thread(() -> {
                if (NativeStore.saveFromPage(app, json)) {
                    NativeStore.scheduleAll(app);
                    TodayWidget.updateAll(app);
                }
            }).start();
        }

        @JavascriptInterface
        public boolean areNotificationsEnabled() {
            return notificationsAllowed();
        }

        @JavascriptInterface
        public void requestNotificationPermission() {
            runOnUiThread(() -> {
                if (Build.VERSION.SDK_INT >= 33
                        && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
                } else {
                    jsNotifPermission(notificationsAllowed());
                }
            });
        }

        @JavascriptInterface
        public void openNotificationSettings() {
            runOnUiThread(() -> {
                try {
                    Intent i;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
                        i.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
                    } else {
                        i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()));
                    }
                    startActivity(i);
                } catch (Exception ignored) {
                }
            });
        }

        @JavascriptInterface
        public boolean showTestNotification(String title, String body) {
            String t = title == null ? "" : (title.length() > 120 ? title.substring(0, 120) : title);
            String b = body == null ? "" : (body.length() > 600 ? body.substring(0, 600) : body);
            return NativeStore.postNotification(getApplicationContext(), NativeStore.NOTIF_TEST, t, b);
        }

        /** Android 8+: asks the launcher to place the widget on the home screen. */
        @JavascriptInterface
        public boolean requestPinWidget() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false;
            try {
                AppWidgetManager awm = getSystemService(AppWidgetManager.class);
                if (awm == null || !awm.isRequestPinAppWidgetSupported()) return false;
                return awm.requestPinAppWidget(new ComponentName(MainActivity.this, TodayWidget.class), null, null);
            } catch (Exception e) {
                return false;
            }
        }

        /** Yearly Jantri: Android's print screen, which also offers "Save as PDF". */
        @JavascriptInterface
        public void printPage(final String jobName) {
            runOnUiThread(() -> {
                try {
                    PrintManager pm = (PrintManager) getSystemService(Context.PRINT_SERVICE);
                    if (pm == null || webView == null) throw new IllegalStateException("No print");
                    String name = jobName == null ? "Punjabi-Jantri" : jobName.replaceAll("[^a-zA-Z0-9._-]", "_");
                    final PrintDocumentAdapter inner = webView.createPrintDocumentAdapter(name);
                    PrintDocumentAdapter adapter = new PrintDocumentAdapter() {
                        @Override
                        public void onStart() {
                            inner.onStart();
                        }

                        @Override
                        public void onLayout(PrintAttributes oldAttributes, PrintAttributes newAttributes,
                                             CancellationSignal cancellationSignal, LayoutResultCallback callback, Bundle extras) {
                            inner.onLayout(oldAttributes, newAttributes, cancellationSignal, callback, extras);
                        }

                        @Override
                        public void onWrite(PageRange[] pages, ParcelFileDescriptor destination,
                                            CancellationSignal cancellationSignal, WriteResultCallback callback) {
                            inner.onWrite(pages, destination, cancellationSignal, callback);
                        }

                        @Override
                        public void onFinish() {
                            inner.onFinish();
                            jsCall("window.__onPrintDone && window.__onPrintDone();");
                        }
                    };
                    pm.print(name, adapter, new PrintAttributes.Builder()
                            .setMediaSize(PrintAttributes.MediaSize.ISO_A4).build());
                } catch (Exception e) {
                    jsCall("window.__onPrintDone && window.__onPrintDone();");
                }
            });
        }

        /** Backup: saves a .json file to Downloads/PunjabiCalendar. */
        @JavascriptInterface
        public void saveTextFile(final String fileName, final String content) {
            if (content == null || content.length() > MAX_BACKUP_CHARS) {
                notifyTextSaveResult(false, null);
                return;
            }
            final String name = sanitizeJsonFileName(fileName);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                    && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                synchronized (MainActivity.this) {
                    pendingTextName = name;
                    pendingTextContent = content;
                }
                runOnUiThread(() -> requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_WRITE_TEXT));
                return;
            }
            new Thread(() -> notifyTextSaveResult(writeTextToDownloads(name, content), "Download/PunjabiCalendar")).start();
        }

        /** Restore: lets the user pick the backup file; the text goes back to the page. */
        @JavascriptInterface
        public void pickTextFile() {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("*/*");
                    startActivityForResult(Intent.createChooser(i, "Backup"), REQ_PICK_FILE);
                } catch (Exception e) {
                    jsCall("window.__onNativeFilePicked && window.__onNativeFilePicked(null, \"failed\");");
                }
            });
        }

        // ---- Live Update ----

        /** The page calls this once it has started; a page that never does is rolled back next time. */
        @JavascriptInterface
        public void webReady(String build) {
            SharedPreferences p = livePrefs();
            int reported;
            try {
                reported = Integer.parseInt(build == null ? "" : build.trim());
            } catch (NumberFormatException e) {
                reported = -1;
            }
            // Only the page that was actually started may clear the "did it start?" marker
            if (reported != runningWebBuild) return;
            p.edit().remove("live_pending_boot").putInt("live_fail_count", 0).apply();
            long last = p.getLong("live_last_check", 0);
            if (System.currentTimeMillis() - last > LIVE_CHECK_EVERY_MS) checkLiveUpdate(false);
        }

        @JavascriptInterface
        public String getLiveUpdateInfo() {
            SharedPreferences p = livePrefs();
            try {
                JSONObject o = new JSONObject();
                o.put("enabled", p.getBoolean("live_enabled", true));
                o.put("running", runningLive ? "live" : "bundled");
                o.put("runningBuild", runningWebBuild);
                o.put("liveBuild", p.getInt("live_build", 0));
                o.put("bundledBuild", bundledWebBuild());
                o.put("nativeBuild", nativeBuild());
                o.put("nativeVersion", nativeVersion());
                return o.toString();
            } catch (Exception e) {
                return "{}";
            }
        }

        @JavascriptInterface
        public void setLiveUpdateEnabled(boolean enabled) {
            livePrefs().edit().putBoolean("live_enabled", enabled).apply();
        }

        @JavascriptInterface
        public void checkLiveUpdateNow() {
            checkLiveUpdate(true);
        }

        /** Restarts the page with the downloaded update (or the built-in page if none). */
        @JavascriptInterface
        public boolean applyLiveUpdate() {
            SharedPreferences p = livePrefs();
            boolean available = p.getBoolean("live_enabled", true) && p.getInt("live_build", 0) > runningWebBuild && liveFile().isFile();
            if (available) runOnUiThread(MainActivity.this::loadAppPage);
            return available;
        }

        // ---- Daily Hukamnama Sahib (read-only hardcoded endpoints, cached offline) ----

        @JavascriptInterface
        public String getCachedHukamnama() {
            return hukamPrefs().getString("payload", "");
        }

        @JavascriptInterface
        public void fetchDailyHukamnama(final boolean force) {
            if (!hukamRunning.compareAndSet(false, true)) return;
            new Thread(() -> {
                String raw = null;
                String source = "banidb";
                try {
                    SharedPreferences hp = hukamPrefs();
                    long fetchedAt = hp.getLong("fetched_at", 0L);
                    if (!force && System.currentTimeMillis() - fetchedAt < 20L * 60L * 1000L) {
                        String cached = hp.getString("raw", null);
                        String cachedSrc = hp.getString("source", "banidb");
                        if (HukamnamaReply.isUsable(cached)) {
                            raw = cached;
                            source = cachedSrc;
                        }
                    }
                    if (raw == null) {
                        HukamnamaReply reply = HukamnamaReply.firstUsable(
                                url -> httpGetLimited(url, MAX_HUKAM_CHARS, "application/json"),
                                new String[][]{{HUKAM_BANIDB_URL, "banidb"}, {HUKAM_FALLBACK_URL, "gurbaninow"}});
                        // Only a usable reply replaces the saved copy
                        if (reply != null) {
                            raw = reply.raw;
                            source = reply.source;
                            JSONObject wrap = new JSONObject();
                            wrap.put("source", source);
                            wrap.put("fetchedAt", System.currentTimeMillis());
                            wrap.put("raw", raw);
                            hp.edit()
                                    .putString("raw", raw)
                                    .putString("source", source)
                                    .putLong("fetched_at", System.currentTimeMillis())
                                    .putString("payload", wrap.toString())
                                    .apply();
                        }
                    }
                } catch (Exception ignored) {
                    raw = null;
                } finally {
                    hukamRunning.set(false);
                }
                final String outRaw = raw;
                final String outSrc = source;
                jsCall("window.__onNativeHukamnama && window.__onNativeHukamnama("
                        + (outRaw == null ? "null" : JSONObject.quote(outRaw)) + ", "
                        + JSONObject.quote(outSrc) + ");");
            }).start();
        }
    }

    @SuppressWarnings("deprecation")
    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        Window window = getWindow();
        window.setStatusBarColor(Color.parseColor("#111A31"));

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#0B1020"));

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        // The app's own page lives in file:///android_asset/, which stays readable with this off;
        // the rest of the phone's file system does not need to be reachable from the page.
        settings.setAllowFileAccess(false);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setAllowContentAccess(false);
        settings.setGeolocationEnabled(false);
        settings.setSaveFormData(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setDefaultTextEncodingName("UTF-8");
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        // The page never needs the internet itself: update checks, Live Update and downloads all go
        // through Java. Blocking it means a bad page (e.g. a tampered Live Update) cannot quietly send
        // the user's notes anywhere.
        settings.setBlockNetworkLoads(true);

        webView.addJavascriptInterface(new AndroidBridge(), "AndroidApp");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return handleNavigation(request.getUrl());
            }

            /** Android 5–6 only call this older version, so links are checked there too. */
            @SuppressWarnings("deprecation")
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return handleNavigation(url == null ? null : Uri.parse(url));
            }

            /** Second wall behind setBlockNetworkLoads: only the app's own files may load. */
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                if (isLocalPageResource(request.getUrl())) return null;
                return blockedResponse();
            }
        });

        webView.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent, String contentDisposition, String mimetype, long contentLength) {
                if (isTrustedHttpsUrl(url)) {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                    } catch (Exception ignored) {
                    }
                }
            }
        });

        setContentView(webView);
        UpdateInstallReceiver.setFailureListener(sessionFailureListener);
        final File startupApk = UpdateApkProvider.apkFile(this);
        new Thread(() -> ApkUpdateValidator.cleanupStaleStartupFiles(startupApk, STALE_UPDATE_APK_AGE_MS)).start();
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::handleBack);
        }
        loadAppPage();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Back from the "Install unknown apps" settings screen: revalidate off the UI thread before launching
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            updateCoordinator.onResumeIfPermitted();
        }
        // Let the calendar move "today" forward if the app was left open past midnight
        if (webView != null) {
            webView.evaluateJavascript("window.__onAppResume && window.__onAppResume();", null);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        boolean grantedNow = grantResults != null && grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (requestCode == REQ_NOTIF) {
            jsNotifPermission(grantedNow && notificationsAllowed());
            final Context app = getApplicationContext();
            new Thread(() -> NativeStore.scheduleAll(app)).start();
            return;
        }
        if (requestCode == REQ_WRITE_TEXT) {
            final String name;
            final String content;
            synchronized (this) {
                name = pendingTextName;
                content = pendingTextContent;
                pendingTextName = null;
                pendingTextContent = null;
            }
            if (name == null || content == null) return;
            if (!grantedNow) {
                notifyTextSaveResult(false, null);
                return;
            }
            new Thread(() -> notifyTextSaveResult(writeTextToDownloads(name, content), "Download/PunjabiCalendar")).start();
            return;
        }
        if (requestCode != REQ_WRITE_STORAGE) return;
        final byte[] bytes;
        final String name;
        synchronized (this) {
            bytes = pendingSaveBytes;
            name = pendingSaveName;
            pendingSaveBytes = null;
            pendingSaveName = null;
        }
        if (bytes == null || name == null) return;
        boolean granted = grantResults != null && grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (!granted) {
            notifySaveResult(false, "permission");
            return;
        }
        new Thread(() -> notifySaveResult(writePngToGallery(bytes, name), null)).start();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_FILE) return;
        final Uri uri = (resultCode == RESULT_OK && data != null) ? data.getData() : null;
        if (uri == null) {
            jsCall("window.__onNativeFilePicked && window.__onNativeFilePicked(null, \"cancelled\");");
            return;
        }
        new Thread(() -> {
            String text = null;
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                if (in != null) text = readAllUtf8(in, MAX_PICKED_BYTES);
            } catch (Exception ignored) {
            }
            jsCall("window.__onNativeFilePicked && window.__onNativeFilePicked("
                    + (text == null ? "null" : JSONObject.quote(text)) + ", " + (text == null ? "\"failed\"" : "null") + ");");
        }).start();
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        handleBack();
    }

    /** The page closes its own dialogs first; when it has nothing to close, the app goes to the background. */
    private void handleBack() {
        if (webView != null) {
            webView.evaluateJavascript("window.__handleAndroidBack ? window.__handleAndroidBack() : false", value -> {
                if (!"true".equals(value)) {
                    runOnUiThread(() -> finish());
                }
            });
        } else {
            finish();
        }
    }
}
