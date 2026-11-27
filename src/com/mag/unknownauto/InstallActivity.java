package com.mag.unknownauto;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentSender;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.InstallSourceInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.content.pm.ResolveInfo;
import android.content.pm.Signature;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.json.JSONArray;
import org.json.JSONObject;

import rikka.shizuku.Shizuku;
import rikka.shizuku.ShizukuRemoteProcess;

/**
 * Installs an APK with the Google Play install-source attribution.
 *
 * <p>Android Auto refuses an app built with the Android for Cars App Library
 * unless its install source traces to Google Play — the "Unknown sources"
 * developer toggle does not cover these apps. A plain {@code adb install}
 * leaves {@code initiatingPackageName=com.android.shell}, which Android Auto
 * rejects outright.
 *
 * <p>The only way to get {@code initiatingPackageName=com.google.android.packageinstaller}
 * (which Android Auto accepts) is to let the on-device system package installer
 * perform the install. This activity does exactly that: it stages the APK,
 * hands it to the system installer as a {@code content://} URI, and sets the
 * installer name to {@code com.android.vending} and the referrer to Google Play
 * in the install intent. The user taps "Install" once.
 *
 * <p>Result on Android 17 (verified on a Pixel 9) and Android 14 (emulator):
 * <pre>
 *   initiatingPackageName = com.google.android.packageinstaller   (Android Auto wants this)
 *   installerPackageName  = com.android.vending                    (set by the intent extra)
 * </pre>
 *
 * <p>Source of the APK, in order:
 * <ol>
 *   <li>{@code --es apk &lt;path&gt;} intent extra (used by the Mac helper), or</li>
 *   <li>the intent's data URI (opening an .apk "with UnknownAuto"), or</li>
 *   <li>{@code getExternalFilesDir()/pending.apk} (the Mac helper pushes here).</li>
 * </ol>
 *
 * <p>Any of these may also be an .xapk ({@link Xapk}). One holding a single APK installs
 * like that APK; one split into several APKs installs them together in one install session.
 * On a rooted phone ({@link Root}) that session is created under Google Play's own account
 * ({@code su <play-uid> pm install-create}) and committed as root, so even a split gets the
 * full Android Auto mark; without root it goes through this app's own PackageInstaller,
 * which Android won't give the Play mark. Expansion files (OBB) are copied to
 * {@code Android/obb/<package>/}.
 */
public final class InstallActivity extends Activity {

    private static final String VENDING = "com.android.vending";
    private static final String GOOGLE_INSTALLER = "com.google.android.packageinstaller";
    private static final String AOSP_INSTALLER = "com.android.packageinstaller";
    private static final String SHIZUKU_PACKAGE = "moe.shizuku.privileged.api";
    private static final String SHIZUKU_MANAGER_PROVIDER = "moe.shizuku.manager.ShizukuManagerProvider";
    private static final String SHIZUKU_API_PERMISSION = "moe.shizuku.manager.permission.API_V23";
    private static final String KOFI_URL = "https://ko-fi.com/forsblomdev";
    private static final int REQ_INSTALL = 1;
    private static final int REQ_PICK = 2;
    private static final int REQ_SESSION = 4;
    private static final int REQ_SHIZUKU = 3000;
    private static final int SHELL_SERVICE_VERSION = 5;
    private static final long BINDER_WAIT_TIMEOUT_MS = 1200L;
    private static final long SHELL_BIND_TIMEOUT_MS = 3500L;
    private static final long INSTALLER_WINDOW_TIMEOUT_MS = 2500L;
    private static final int MAX_DIRECT_SHELL_OUTPUT = 256 * 1024;
    private static final String INCOMING = "incoming.apk"; // a picked file, copied into cache
    private static final String BUNDLE_DIR = "bundle";     // an XAPK's APKs and OBBs, unpacked

    private TextView log;
    private TextView banner;        // big, prominent success/failure line
    private ScrollView scroll;
    private Button detailsButton;
    private View detailsSpacer;
    private Button loadButton;      // "Load APK or XAPK…"
    private Button installButton;   // "Install <app> for Android Auto" (enabled only when staged)
    private Button mergeButton;     // "Merge into 1 APK (re-signs)" for split XAPK without root
    private String targetPackage;   // package name parsed from the staged APK
    private String stagedLabel;     // app label of the staged APK
    private File staged;            // cacheDir/install.apk
    private PackageInfo stagedInfo; // the staged APK as parsed (version, signing key)
    private long installedBefore;   // target's lastUpdateTime before this install; 0 = absent
    private long installStartedAt;  // when this install's first try began (start of its log)
    private boolean awaitingBinder; // staged and waiting for Shizuku's binder to connect
    private boolean launchInFlight; // prevents stacked duplicate clicks during async Shizuku bind
    private boolean verifyPending;  // an install was launched; verify when we come back
    private boolean sawPause;       // the installer actually took the foreground
    private int launchGen;          // bumped per installer launch: a verify queued earlier is dropped
    private boolean viaShell;       // this attempt launched the installer as shell (Shizuku)
    private boolean retried;        // this install already tried the other launch path
    private boolean triedViewFallback;
    private boolean hyperOsHintPrinted;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private Runnable pendingBinderTimeout;
    private Runnable pendingLaunchWatchdog;
    private int shellServiceTagSeq;
    private volatile boolean preferDirectShizukuProcess;
    private Xapk bundle;            // the loaded XAPK when it has splits or OBBs; else null
    // Loads (copy, unpack, parse) run here in order, off the UI thread.
    private final java.util.concurrent.ExecutorService loader =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private boolean splitInstall;   // this install is a split XAPK's session (no Play mark)
    private volatile boolean knownHasRoot; // cached root availability for split UI
    private volatile boolean merging;      // true while SplitMerger is running on a worker thread

    /**
     * Remembered per phone: whether the installer keeps the Play mark when the shell
     * starts it (true on current Android) or only when an app without INSTALL_PACKAGES
     * does (some Android 17 builds have that check inverted).
     */
    private static final String SHELL_KEEPS_MARK = "shellKeepsMark";

    private final Shizuku.OnBinderReceivedListener binderListener =
            new Shizuku.OnBinderReceivedListener() {
        @Override
        public void onBinderReceived() {
            if (awaitingBinder) {
                awaitingBinder = false;
                cancelBinderWaitTimeout();
                runOnUiThread(() -> shizukuProceed());
            }
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        buildUi();
        print(deviceLine());
        knownHasRoot = Root.binaryPresent();
        if (knownHasRoot) {
            print(getString(R.string.log_root_detected));
        }
        try {
            Shizuku.addBinderReceivedListenerSticky(binderListener);
        } catch (Throwable ignore) {
            // Shizuku classes always present; guard anyway
        }
        handleIntent();
    }

    /**
     * Handles the current intent (onCreate and onNewIntent): loads any APK, never installs.
     * Off the UI thread, as an XAPK can be large; loads run one at a time.
     */
    private void handleIntent() {
        final Intent it = getIntent();
        clearStaged();
        loader.execute(() -> {
            final File src = resolveSource(it);
            final boolean ok = src != null && stage(src);
            runOnUiThread(() -> afterLoad(it, src, ok));
        });
    }

    private void afterLoad(Intent it, File src, boolean ok) {
        if (src == null) {
            print(getString(R.string.log_no_apk_loaded), Color.rgb(0xB0, 0x60, 0x00));
            return;
        }
        if (!ok) {
            return;
        }
        // "stage + grant only": stage the APK and grant read to the installer, but
        // let the SHELL (adb / Shizuku) launch the system installer, so the install
        // name com.android.vending is honoured.
        if (it != null && it.getBooleanExtra("stageonly", false)) {
            if (isSplit()) {
                print(getString(R.string.log_stageonly_single_only), Color.RED);
                return;
            }
            grantToInstallers(ApkProvider.uriFor());
            print(getString(R.string.log_stageonly_done));
            print("content://" + ApkProvider.AUTHORITY + "/" + ApkProvider.NAME);
            print(getString(R.string.log_stageonly_hint));
            return;
        }
        // Loaded only — the user taps “Install” to install it. (No auto-install on open.)
        if (banner != null) {
            banner.setVisibility(View.GONE);
        }
        print(readyLine());
    }

    private String readyLine() {
        return getString(isSplit() ? R.string.log_ready_split : R.string.log_ready_single,
                stagedLabel);
    }

    /** Phone, Android version and installer version: what a bug report needs first. */
    private String deviceLine() {
        ComponentName sys = systemInstallerActivity();
        String pi;
        if (sys == null) {
            pi = getString(R.string.device_installer_none);
        } else {
            try {
                pi = getPackageManager().getPackageInfo(sys.getPackageName(), 0).versionName;
            } catch (Throwable t) {
                pi = "?";
            }
            pi = (GOOGLE_INSTALLER.equals(sys.getPackageName()) ? "" : sys.getPackageName() + " ")
                    + pi;
        }
        return getString(R.string.device_line_fmt, Build.MANUFACTURER, Build.MODEL,
                Build.VERSION.RELEASE, Build.VERSION.SDK_INT, pi);
    }

    /**
     * The system package installer's entry activity, which the shell starts by name:
     * Google's, else AOSP's (GrapheneOS, LineageOS and other builds without Google's), else
     * the phone maker's own. Null if no system app takes APK installs. Some phones ship
     * Google's installer package with its entry activity removed or turned off; naming it
     * there fails with "Activity class … does not exist" (startActivity −92).
     */
    private ComponentName systemInstallerActivity() {
        List<ComponentName> ordered = systemInstallerActivities();
        return ordered.isEmpty() ? null : ordered.get(0);
    }

    /**
     * Ordered list of system package installers eligible to handle APK installs:
     * Google's first, then AOSP's, then OEM installers (e.g. Xiaomi MIUI/HyperOS), then others.
     */
    private List<ComponentName> systemInstallerActivities() {
        Intent probe = new Intent(Intent.ACTION_INSTALL_PACKAGE);
        probe.setDataAndType(ApkProvider.uriFor(), "application/vnd.android.package-archive");
        List<ResolveInfo> handlers;
        try {
            handlers = getPackageManager().queryIntentActivities(probe,
                    PackageManager.MATCH_DEFAULT_ONLY);
        } catch (Throwable t) {
            return Collections.emptyList();
        }
        List<ComponentName> sysComponents = new ArrayList<>();
        List<String> sysPackages = new ArrayList<>();
        for (ResolveInfo ri : handlers) {
            String p = ri.activityInfo.packageName;
            if (!isSystemApp(p)) {
                continue;
            }
            sysComponents.add(new ComponentName(p, ri.activityInfo.name));
            sysPackages.add(p);
        }
        List<Integer> order = InstallerLaunchPolicy.orderInstallerIndices(sysPackages);
        List<ComponentName> ranked = new ArrayList<>(order.size());
        for (int idx : order) {
            ranked.add(sysComponents.get(idx));
        }
        return ranked;
    }

    /** Grants read on the staged-APK URI to the system package installers. */
    private void grantToInstallers(Uri uri) {
        grantToInstallers(uri, systemInstallerActivities());
    }

    private void grantToInstallers(Uri uri, List<ComponentName> installers) {
        // the shell path can't put a grant flag on its intent: grant all system installers
        // here too, including OEM backups such as Xiaomi's installer
        List<String> pkgs = new ArrayList<>(Arrays.asList(GOOGLE_INSTALLER, AOSP_INSTALLER, VENDING));
        if (installers != null) {
            for (ComponentName cn : installers) {
                if (cn != null) {
                    pkgs.add(cn.getPackageName());
                }
            }
        }
        for (String p : pkgs) {
            if (p == null) {
                continue;
            }
            try {
                grantUriPermission(p, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignore) {
                // not installed; harmless
            }
        }
    }

    // --- source resolution -------------------------------------------------

    private File resolveSource(Intent it) {
        String path = it != null ? it.getStringExtra("apk") : null;
        if (path != null) {
            File f = new File(path);
            if (f.isFile()) {
                return f;
            }
            print(getString(R.string.log_apk_path_missing, path), Color.RED);
        }
        if (it != null && it.getData() != null) {
            File f = copyUri(it.getData());
            if (f != null) {
                return f;
            }
        }
        File pending = new File(getExternalFilesDir(null), "pending.apk");
        if (pending.isFile()) {
            return pending;
        }
        return null;
    }

    /** Copies a content:// or file:// URI into cache so we can parse and serve it. */
    private File copyUri(Uri uri) {
        File out = new File(getCacheDir(), INCOMING);
        try (InputStream in = getContentResolver().openInputStream(uri);
             OutputStream os = new FileOutputStream(out)) {
            if (in == null) {
                return null;
            }
            copy(in, os);
            return out;
        } catch (Exception e) {
            print(getString(R.string.log_read_apk_error, String.valueOf(e.getMessage())), Color.RED);
            return null;
        }
    }

    // --- staging -----------------------------------------------------------

    /** Loads an APK or an XAPK (told apart by content, not by name). */
    private boolean stage(File src) {
        print(getString(R.string.log_loading));
        bundle = null;
        Xapk.deleteTree(new File(getCacheDir(), BUNDLE_DIR));
        if (Xapk.isBundle(src)) {
            return stageBundle(src);
        }
        boolean ok = stageApk(src, true);
        updateInstallButton();
        return ok;
    }

    /**
     * Unpacks an XAPK. A single APK is then staged like any APK (Play mark as usual);
     * several stay unpacked for one session install, which can't carry the Play mark.
     */
    private boolean stageBundle(File src) {
        Xapk x;
        try {
            x = Xapk.extract(this, src, new File(getCacheDir(), BUNDLE_DIR));
        } catch (Exception e) {
            print(getString(R.string.log_read_xapk_error, String.valueOf(e.getMessage())), Color.RED);
            clearStaged();
            return false;
        }
        if (src.equals(new File(getCacheDir(), INCOMING))) {
            src.delete(); // its contents are unpacked; don't keep the XAPK twice
        }
        print(getString(R.string.log_xapk_summary, x.describe(this)));
        boolean split = x.apks.size() > 1;
        if (!stageApk(x.base, !split)) {
            return false;
        }
        if (x.packageName != null && !x.packageName.isEmpty()
                && !x.packageName.equals(targetPackage)) {
            print(getString(R.string.log_xapk_pkg_mismatch, x.packageName, targetPackage),
                    Color.RED);
            clearStaged();
            return false;
        }
        for (int i = x.obbs.size() - 1; i >= 0; i--) {
            if (!x.obbs.get(i).pkg.equals(targetPackage)) {
                print(getString(R.string.log_xapk_ignoring_obb, x.obbs.get(i).pkg),
                        Color.rgb(0xB0, 0x60, 0x00));
                x.obbs.remove(i);
            }
        }
        if (!split) {
            x.base.delete(); // staged as install.apk
        }
        bundle = split || !x.obbs.isEmpty() ? x : null;
        if (split) {
            print(getString(R.string.log_xapk_split_notice, x.apks.size()),
                    Color.rgb(0xB0, 0x60, 0x00));
            if (Root.binaryPresent()) {
                probeRootAsync();
            } else {
                knownHasRoot = false;
            }
        }
        updateInstallButton();
        return true;
    }

    /** Refreshes {@link #knownHasRoot} asynchronously when su exists on the device. */
    private void probeRootAsync() {
        new Thread(() -> {
            String out = Root.run("echo UA_ROOT_$(id -u)");
            knownHasRoot = out != null && out.contains("UA_ROOT_0");
            updateInstallButton();
        }).start();
    }

    /** True if the loaded app is a split XAPK (installed by session, without the mark). */
    private boolean isSplit() {
        return bundle != null && bundle.apks.size() > 1;
    }

    /**
     * Parses an APK and makes it the loaded app. With {@code copy} it is first copied to
     * install.apk, the one file ApkProvider serves to the system installer.
     */
    private boolean stageApk(File src, boolean copy) {
        if (copy) {
            staged = new File(getCacheDir(), ApkProvider.NAME);
            try (InputStream in = new FileInputStream(src);
                 OutputStream os = new FileOutputStream(staged)) {
                copy(in, os);
            } catch (Exception e) {
                print(getString(R.string.log_stage_apk_error, String.valueOf(e.getMessage())),
                        Color.RED);
                clearStaged();
                return false;
            }
        } else {
            staged = src;
        }
        PackageInfo pi = getPackageManager().getPackageArchiveInfo(staged.getAbsolutePath(),
                signingFlag());
        if (pi == null) {
            print(getString(R.string.log_invalid_apk, String.valueOf(src)), Color.RED);
            clearStaged();
            return false;
        }
        stagedInfo = pi;
        targetPackage = pi.packageName;
        stagedLabel = targetPackage;
        try {
            ApplicationInfo ai = pi.applicationInfo;
            if (ai != null) {
                ai.sourceDir = staged.getAbsolutePath();
                ai.publicSourceDir = staged.getAbsolutePath();
                stagedLabel = String.valueOf(getPackageManager().getApplicationLabel(ai));
            }
        } catch (Throwable ignore) {
            // keep the package name as the label
        }
        print(getString(R.string.log_loaded_apk, stagedLabel, targetPackage,
                String.valueOf(pi.versionName), staged.length() / 1024));
        return true;
    }

    // --- install permission ------------------------------------------------

    private boolean ensureInstallPermission() {
        if (getPackageManager().canRequestPackageInstalls()) {
            return true;
        }
        print(getString(R.string.log_need_install_perm), Color.rgb(0xB0, 0x60, 0x00));
        revealDetails();
        startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + getPackageName())));
        return false;
    }

    // --- before installing: refuse what Android would refuse anyway ---------

    /**
     * Notes the target's current install time (so verify() can tell "not installed"
     * from "installed without the Play mark") and stops installs Android would refuse
     * anyway — a downgrade or a different signing key — with the fix. Without this the
     * installer fails, the old sideload record stays, and it looks like a rejection.
     */
    private boolean preflight() {
        PackageInfo old = installedInfo(targetPackage);
        installedBefore = old != null ? old.lastUpdateTime : 0;
        if (old == null) {
            return true;
        }
        String label = labelFor(targetPackage);
        print(getString(R.string.log_already_installed,
                String.valueOf(old.versionName), String.valueOf(installerOf(targetPackage))));
        if (versionCode(old) > versionCode(stagedInfo)) {
            showBanner(getString(R.string.banner_downgrade, label, String.valueOf(old.versionName)),
                    Color.RED);
            print(getString(R.string.log_downgrade), Color.RED);
            return false;
        }
        if (!sameSigner(stagedInfo, old)) {
            showBanner(getString(R.string.banner_wrong_key, label), Color.RED);
            print(getString(R.string.log_wrong_key), Color.RED);
            return false;
        }
        return true;
    }

    private static int signingFlag() {
        return Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES : 0;
    }

    private PackageInfo installedInfo(String pkg) {
        try {
            return getPackageManager().getPackageInfo(pkg, signingFlag());
        } catch (PackageManager.NameNotFoundException e) {
            return null;
        }
    }

    private String installerOf(String pkg) {
        try {
            return Build.VERSION.SDK_INT >= 30
                    ? getPackageManager().getInstallSourceInfo(pkg).getInstallingPackageName()
                    : getPackageManager().getInstallerPackageName(pkg);
        } catch (Throwable t) {
            return null;
        }
    }

    @SuppressWarnings("deprecation")
    private static long versionCode(PackageInfo pi) {
        return Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
    }

    /** True if the new APK can update the installed one (same key, or a rotation of it). */
    private static boolean sameSigner(PackageInfo apk, PackageInfo installed) {
        if (Build.VERSION.SDK_INT < 28 || apk.signingInfo == null
                || installed.signingInfo == null) {
            return true; // can't tell: let the installer decide
        }
        Signature[] current = installed.signingInfo.getApkContentsSigners();
        Signature[] accepted = apk.signingInfo.hasMultipleSigners()
                ? apk.signingInfo.getApkContentsSigners()
                : apk.signingInfo.getSigningCertificateHistory();
        return Arrays.asList(accepted).containsAll(Arrays.asList(current));
    }

    // --- the actual install ------------------------------------------------

    private void launchInstaller() {
        Uri uri = ApkProvider.uriFor();
        grantToInstallers(uri);

        Intent in = buildNormalInstallIntent(Intent.ACTION_INSTALL_PACKAGE, uri);
        String pinned = systemInstallerFor(in);
        if (pinned != null) {
            in.setPackage(pinned);
        }
        if (startNormalInstallerIntent(in)) {
            return;
        }
        if (pinned != null) {
            in.setPackage(null);
            if (startNormalInstallerIntent(in)) {
                return;
            }
        }
        tryNormalViewFallback(uri);
    }

    private Intent buildNormalInstallIntent(String action, Uri uri) {
        Intent in = new Intent(action);
        in.setDataAndType(uri, "application/vnd.android.package-archive");
        in.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);

        // This is the attribution Android Auto reads back. The system installer
        // becomes the initiator; these extras make the installer name Google Play.
        in.putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true);
        in.putExtra(Intent.EXTRA_RETURN_RESULT, true);
        in.putExtra("android.intent.extra.INSTALLER_PACKAGE_NAME", VENDING);
        in.putExtra("android.content.pm.extra.VERIFICATION_INSTALLER_PACKAGE", VENDING);
        in.putExtra("android.intent.extra.INSTALL_REASON", 1); // POLICY/USER
        in.putExtra(Intent.EXTRA_REFERRER_NAME, "android-app://" + VENDING);
        in.putExtra(Intent.EXTRA_REFERRER, Uri.parse("android-app://" + VENDING));
        in.putExtra("android.intent.extra.ORIGINATING_URI",
                Uri.parse("https://play.google.com/store/apps/details?id=" + targetPackage));
        if (Build.VERSION.SDK_INT >= 34) {
            in.putExtra("android.content.pm.extra.REQUEST_UPDATE_OWNERSHIP", true);
        }
        return in;
    }

    private boolean startNormalInstallerIntent(Intent in) {
        cancelLaunchWatchdog();
        try {
            verifyPending = true;
            sawPause = false;
            viaShell = false;
            launchInFlight = true;
            final int gen = ++launchGen;
            if (!retried) { // a retry keeps the first try's start, so the log shows both
                installStartedAt = System.currentTimeMillis();
            }
            startActivityForResult(in, REQ_INSTALL);
            print(getString(R.string.log_tap_install));
            scheduleNormalLaunchWatchdog(gen);
            return true;
        } catch (Exception e) {
            verifyPending = false;
            launchInFlight = false;
            print(getString(R.string.log_no_installer_handled, String.valueOf(e.getMessage())),
                    Color.RED);
            revealDetails();
            return false;
        }
    }

    private boolean tryNormalViewFallback(Uri uri) {
        if (triedViewFallback) {
            return false;
        }
        triedViewFallback = true;
        print(getString(R.string.log_trying_view_fallback), Color.rgb(0xB0, 0x60, 0x00));
        Intent view = buildNormalInstallIntent(Intent.ACTION_VIEW, uri);
        String pinned = systemInstallerFor(view);
        if (pinned != null) {
            view.setPackage(pinned);
        }
        if (startNormalInstallerIntent(view)) {
            return true;
        }
        if (pinned != null) {
            view.setPackage(null);
            return startNormalInstallerIntent(view);
        }
        return false;
    }

    private void scheduleNormalLaunchWatchdog(final int gen) {
        cancelLaunchWatchdog();
        pendingLaunchWatchdog = () -> {
            pendingLaunchWatchdog = null;
            if (gen != launchGen || !verifyPending || sawPause) {
                return;
            }
            verifyPending = false;
            launchInFlight = false;
            print(getString(R.string.log_normal_installer_no_window),
                    Color.rgb(0xB0, 0x60, 0x00));
            revealDetails();
            if (!triedViewFallback && staged != null) {
                tryNormalViewFallback(ApkProvider.uriFor());
            }
        };
        mainHandler.postDelayed(pendingLaunchWatchdog, INSTALLER_WINDOW_TIMEOUT_MS);
    }

    /**
     * The installer the install intent must go to, or null to let Android pick as it always
     * has. Null whenever only system installers take APK installs. A third-party installer
     * app (InstallerX and the like) may be set as the default for them, and its installs
     * never carry the Play mark: it installs as itself, or through Shizuku as the shell.
     * Then the intent names the system installer: Google's, else AOSP's, else another one.
     */
    private String systemInstallerFor(Intent in) {
        List<ResolveInfo> handlers;
        try {
            handlers = getPackageManager().queryIntentActivities(in,
                    PackageManager.MATCH_DEFAULT_ONLY);
        } catch (Throwable t) {
            return null;
        }
        List<String> others = new ArrayList<>();
        for (ResolveInfo ri : handlers) {
            String p = ri.activityInfo.packageName;
            if (!isSystemApp(p) && !others.contains(p)) {
                others.add(p);
            }
        }
        if (others.isEmpty()) {
            return null;
        }
        StringBuilder names = new StringBuilder();
        for (String p : others) {
            names.append(names.length() > 0 ? ", " : "").append(appName(p));
        }
        ComponentName sys = systemInstallerActivity();
        String pick = sys == null ? null : sys.getPackageName();
        if (pick == null) {
            print(getString(R.string.log_only_third_party_installer, names.toString()),
                    Color.rgb(0xB0, 0x60, 0x00));
        } else {
            print(getString(R.string.log_using_system_installer, names.toString(), pick));
        }
        return pick;
    }

    private boolean isSystemApp(String pkg) {
        try {
            return (getPackageManager().getApplicationInfo(pkg, 0).flags
                    & ApplicationInfo.FLAG_SYSTEM) != 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /** An app's label, or its package name if it has none or isn't installed. */
    private String appName(String pkg) {
        try {
            PackageManager pm = getPackageManager();
            return pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
        } catch (Throwable t) {
            return pkg;
        }
    }

    /**
     * Names the installer app that did this install when it wasn't the system installer
     * ("" when its name isn't recorded), else null. On the app path the system installer
     * always records itself as the initiator, so the shell there means an app like
     * InstallerX installed it through Shizuku.
     */
    private String thirdPartyInstaller(String initiating, String installer) {
        if (installer != null && !VENDING.equals(installer)
                && !"com.android.shell".equals(installer) && !isSystemApp(installer)) {
            return appName(installer);
        }
        if (!viaShell && "com.android.shell".equals(initiating)) {
            return "";
        }
        return null;
    }

    @Override
    protected void onPause() {
        super.onPause();
        cancelLaunchWatchdog();
        launchInFlight = false;
        if (verifyPending) {
            sawPause = true; // the installer / Play Protect took the foreground
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        launchInFlight = false;
        if (verifyPending && sawPause) {
            verifyPending = false;
            sawPause = false;
            // let PackageManager settle after the install completes
            final int gen = launchGen;
            mainHandler.postDelayed(() -> {
                if (gen == launchGen) {
                    verify();
                }
            }, 600);
        }
    }

    // --- phone-only path: drive the installer as shell via Shizuku ----------

    /**
     * Installs using Shizuku: the installer runs as the shell user, so the result is
     * initiator=packageinstaller AND installer=com.android.vending — fully on-device,
     * no computer. Returns true if it took over (running, or asked for permission),
     * false if Shizuku is unavailable so the caller can fall back.
     */
    private boolean tryShizukuInstall() {
        if (staged == null || targetPackage == null) {
            return false;
        }
        cancelBinderWaitTimeout();
        cancelLaunchWatchdog();
        try {
            if (Shizuku.pingBinder()) {
                awaitingBinder = false;
                launchInFlight = true;
                shizukuProceed();
                return true;
            }
            if (!isShizukuInstalled()) {
                return false; // no Shizuku at all -> caller falls back to the app path
            }
            // Binder not connected yet (either starting up or Shizuku is stopped).
            // Wait briefly for the sticky listener, then fall back cleanly.
            awaitingBinder = true;
            launchInFlight = true;
            final int expectedGen = ++launchGen;
            print(getString(R.string.log_shizuku_connecting), Color.rgb(0xB0, 0x60, 0x00));
            pendingBinderTimeout = () -> {
                pendingBinderTimeout = null;
                if (!awaitingBinder || launchGen != expectedGen) {
                    return;
                }
                awaitingBinder = false;
                launchInFlight = false;
                print(getString(R.string.log_shizuku_not_started_fallback),
                        Color.rgb(0xB0, 0x60, 0x00));
                revealDetails();
                if (ensureInstallPermission()) {
                    launchInstaller();
                }
            };
            mainHandler.postDelayed(pendingBinderTimeout, BINDER_WAIT_TIMEOUT_MS);
            return true; // took over; falls back automatically after timeout if binder is down
        } catch (Throwable t) {
            awaitingBinder = false;
            launchInFlight = false;
            print(getString(R.string.log_shizuku_unavailable, String.valueOf(t.getMessage())),
                    Color.rgb(0xB0, 0x60, 0x00));
            return false;
        }
    }

    private boolean isShizukuInstalled() {
        try {
            if (Shizuku.pingBinder()) {
                return true;
            }
        } catch (Throwable ignore) {
            // fall through to package/provider checks
        }
        return findShizukuManagerPackage() != null;
    }

    /**
     * Returns the installed Shizuku manager package or a compatible fork (such as Shevery),
     * or null if none is found.
     */
    private String findShizukuManagerPackage() {
        PackageManager pm = getPackageManager();
        try {
            List<ProviderInfo> providers = pm.queryContentProviders(null, 0, 0);
            if (providers != null) {
                for (ProviderInfo p : providers) {
                    if (SHIZUKU_MANAGER_PROVIDER.equals(p.name)) {
                        return p.packageName;
                    }
                }
            }
        } catch (RuntimeException ignore) {
            // fall back to package / permission checks
        }
        try {
            pm.getPackageInfo(SHIZUKU_PACKAGE, 0);
            return SHIZUKU_PACKAGE;
        } catch (PackageManager.NameNotFoundException ignore) {
            // no official package
        }
        try {
            return pm.getPermissionInfo(SHIZUKU_API_PERMISSION, 0).packageName;
        } catch (Throwable ignore) {
            return null;
        }
    }

    /** Binder is connected: check permission (request once), then run the install. */
    private void shizukuProceed() {
        try {
            if (Shizuku.isPreV11()) {
                print(getString(R.string.log_shizuku_old), Color.rgb(0xB0, 0x60, 0x00));
                revealDetails();
                launchInFlight = false;
                shellLaunchFailed();
                return;
            }
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                launchInFlight = false;
                Shizuku.addRequestPermissionResultListener(permListener);
                Shizuku.requestPermission(REQ_SHIZUKU);
                print(getString(R.string.log_shizuku_request_perm));
                return;
            }
            runViaShizuku();
        } catch (Throwable t) {
            launchInFlight = false;
            print(getString(R.string.log_shizuku_error, String.valueOf(t.getMessage())), Color.RED);
            revealDetails();
            shellLaunchFailed();
        }
    }

    private final Shizuku.OnRequestPermissionResultListener permListener =
            new Shizuku.OnRequestPermissionResultListener() {
        @Override
        public void onRequestPermissionResult(int requestCode, int grantResult) {
            if (requestCode != REQ_SHIZUKU) {
                return;
            }
            Shizuku.removeRequestPermissionResultListener(this);
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                launchInFlight = true;
                runViaShizuku();
            } else {
                launchInFlight = false;
                print(getString(R.string.log_shizuku_perm_denied), Color.RED);
                revealDetails();
                shellLaunchFailed();
            }
        }
    };

    private void runViaShizuku() {
        // Android 14 and older take the installer's caller from who waits for its result,
        // and `am start` waits for none: the installer then checks the shell itself, which
        // never declares REQUEST_INSTALL_PACKAGES, and aborts. There the shell starts it
        // with this activity as the result target instead: the caller is UnknownAuto (it
        // declares the permission, so it needs "Install unknown apps") and the launcher is
        // the shell (so the Play name is kept). Android 15+ checks the launcher only.
        final boolean asResultFirst = Build.VERSION.SDK_INT <= 34;
        if (asResultFirst && !ensureInstallPermission()) {
            launchInFlight = false;
            return;
        }
        List<ComponentName> installers = systemInstallerActivities();
        if (installers.isEmpty()) {
            print(getString(R.string.log_no_system_installer), Color.rgb(0xB0, 0x60, 0x00));
            revealDetails();
            shellLaunchFailed();
            return;
        }
        grantToInstallers(ApkProvider.uriFor(), installers);
        if (!retried) { // a retry keeps the first try's start, so the log shows both
            installStartedAt = System.currentTimeMillis();
        }
        launchInFlight = true;
        tryShizukuCandidate(installers, 0, asResultFirst);
    }

    private void tryShizukuCandidate(final List<ComponentName> installers, final int idx,
            final boolean foregroundToken) {
        if (idx >= installers.size()) {
            shellLaunchFailed();
            return;
        }
        final ComponentName target = installers.get(idx);
        if (idx > 0 && !foregroundToken) {
            print(getString(R.string.log_trying_backup_installer, target.getPackageName()),
                    Color.rgb(0xB0, 0x60, 0x00));
        }
        if (foregroundToken) {
            launchShizukuForeground(installers, idx, target);
        } else {
            launchShizukuAmStart(installers, idx, target);
        }
    }

    private void launchShizukuForeground(final List<ComponentName> installers, final int idx,
            final ComponentName target) {
        final int expectedGen = ++launchGen;
        print(getString(Build.VERSION.SDK_INT <= 34
                ? R.string.log_shizuku_launching
                : R.string.log_shizuku_launching_fg, target.getPackageName()));
        print(getString(R.string.log_shizuku_tap_hint));
        final Intent in = shellInstallIntent(target);
        final IBinder self = getWindow() != null ? getWindow().getAttributes().token : null;
        if (self == null) {
            advanceShizukuCandidate(installers, idx, true);
            return;
        }
        withShell(s -> s.startForResult(in, self, REQ_INSTALL), () -> {
            if (launchGen != expectedGen) {
                return;
            }
            verifyPending = true;
            sawPause = false;
            viaShell = true;
        }, out -> {
            if (launchGen != expectedGen) {
                return;
            }
            if ("ok".equals(out)) {
                print(getString(R.string.log_installer_launched_shell));
                scheduleShellLaunchWatchdog(expectedGen, installers, idx, true);
            } else {
                verifyPending = false;
                sawPause = false;
                print(getString(R.string.log_installer_launch_failed, String.valueOf(out)),
                        Color.RED);
                revealDetails();
                maybePrintHyperOsHint();
                advanceShizukuCandidate(installers, idx, true);
            }
        });
    }

    private void launchShizukuAmStart(final List<ComponentName> installers, final int idx,
            final ComponentName target) {
        final int expectedGen = ++launchGen;
        print(getString(R.string.log_shizuku_launching, target.getPackageName()));
        print(getString(R.string.log_shizuku_tap_hint));
        shell(installerCommand(target), () -> {
            if (launchGen != expectedGen) {
                return;
            }
            verifyPending = true;
            sawPause = false;
            viaShell = true;
        }, out -> {
            if (launchGen != expectedGen) {
                return;
            }
            if (InstallerLaunchPolicy.isShellLaunchOutputError(out)) {
                verifyPending = false;
                sawPause = false;
                print(getString(R.string.log_installer_launch_failed, String.valueOf(out)),
                        Color.RED);
                revealDetails();
                maybePrintHyperOsHint();
                advanceShizukuCandidate(installers, idx, false);
            } else {
                print(getString(R.string.log_installer_launched_shell));
                scheduleShellLaunchWatchdog(expectedGen, installers, idx, false);
            }
        });
    }

    private void scheduleShellLaunchWatchdog(final int gen, final List<ComponentName> installers,
            final int idx, final boolean triedForeground) {
        cancelLaunchWatchdog();
        pendingLaunchWatchdog = () -> {
            pendingLaunchWatchdog = null;
            if (gen != launchGen || !verifyPending || sawPause) {
                return;
            }
            verifyPending = false;
            print(getString(R.string.log_installer_no_window,
                    installers.get(idx).getPackageName()), Color.rgb(0xB0, 0x60, 0x00));
            revealDetails();
            maybePrintHyperOsHint();
            advanceShizukuCandidate(installers, idx, triedForeground);
        };
        mainHandler.postDelayed(pendingLaunchWatchdog, INSTALLER_WINDOW_TIMEOUT_MS);
    }

    private void advanceShizukuCandidate(final List<ComponentName> installers, final int idx,
            final boolean justTriedForeground) {
        if (!justTriedForeground && Build.VERSION.SDK_INT >= 35
                && !preferDirectShizukuProcess
                && getPackageManager().canRequestPackageInstalls()) {
            tryShizukuCandidate(installers, idx, true);
            return;
        }
        if (idx + 1 < installers.size()) {
            tryShizukuCandidate(installers, idx + 1, Build.VERSION.SDK_INT <= 34);
            return;
        }
        shellLaunchFailed();
    }

    private void maybePrintHyperOsHint() {
        if (!hyperOsHintPrinted
                && InstallerLaunchPolicy.isXiaomiFamily(Build.MANUFACTURER, Build.BRAND)) {
            hyperOsHintPrinted = true;
            print(getString(R.string.log_hyperos_shell_hint), Color.rgb(0xB0, 0x60, 0x00));
        }
    }

    /**
     * The shell couldn't start the installer at all: install the normal way instead (once),
     * where Android picks the installer itself. The verify step then says whether this
     * phone kept the Play mark.
     */
    private void shellLaunchFailed() {
        cancelLaunchWatchdog();
        verifyPending = false;
        sawPause = false;
        launchInFlight = false;
        launchGen++; // drop a verify queued by the failed launch's cancelled result
        if (retried) {
            revealDetails();
            return;
        }
        retried = true;
        revealDetails();
        maybePrintHyperOsHint();
        print(getString(R.string.log_trying_normal_way), Color.rgb(0xB0, 0x60, 0x00));
        if (ensureInstallPermission()) {
            launchInstaller();
        }
    }

    private interface ShellDone {
        void done(String output); // null = could not run
    }

    private interface ShellCall {
        String call(IShellService s) throws Exception;
    }

    /** Runs argv as the shell user through Shizuku; done gets its output on the UI thread. */
    private void shell(final String[] cmd, final ShellDone done) {
        shell(cmd, null, done);
    }

    private void shell(final String[] cmd, final Runnable onBeforeExec, final ShellDone done) {
        if (preferDirectShizukuProcess) {
            runDirectShizukuProcessAsync(cmd, onBeforeExec, done);
            return;
        }
        withShell(s -> s.run(cmd), onBeforeExec, out -> {
            if (out == null) {
                preferDirectShizukuProcess = true;
                print(getString(R.string.log_shizuku_userservice_timeout),
                        Color.rgb(0xB0, 0x60, 0x00));
                runDirectShizukuProcessAsync(cmd, onBeforeExec, done);
            } else {
                done.done(out);
            }
        });
    }

    private void withShell(final ShellCall call, final ShellDone done) {
        withShell(call, null, done);
    }

    /**
     * Binds the shell-user service through Shizuku with a bounded timeout and makes one call on it;
     * done gets its return value on the UI thread (null if bind/call timed out or failed).
     */
    private void withShell(final ShellCall call, final Runnable onBeforeExec, final ShellDone done) {
        final String tag = shellServiceTagSeq == 0 ? "shell" : "shell-" + shellServiceTagSeq;
        final Shizuku.UserServiceArgs args = new Shizuku.UserServiceArgs(
                new ComponentName(getPackageName(), ShellService.class.getName()))
                .daemon(false).processNameSuffix("shell").tag(tag)
                .debuggable(false).version(SHELL_SERVICE_VERSION);
        final AtomicBoolean settled = new AtomicBoolean(false);
        final ServiceConnection[] connHolder = new ServiceConnection[1];
        final Runnable bindTimeout = () -> {
            if (settled.compareAndSet(false, true)) {
                shellServiceTagSeq++;
                unbindUserServiceQuietly(args, connHolder[0]);
                done.done(null);
            }
        };
        final ServiceConnection conn = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, final IBinder binder) {
                mainHandler.removeCallbacks(bindTimeout);
                if (!settled.compareAndSet(false, true)) {
                    unbindUserServiceQuietly(args, this);
                    return;
                }
                if (onBeforeExec != null) {
                    onBeforeExec.run();
                }
                final ServiceConnection self = this;
                new Thread(() -> {
                    String out;
                    try {
                        out = call.call(IShellService.Stub.asInterface(binder));
                    } catch (Throwable t) {
                        out = null;
                    }
                    final String o = out;
                    runOnUiThread(() -> done.done(o));
                    unbindUserServiceQuietly(args, self);
                }).start();
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                mainHandler.removeCallbacks(bindTimeout);
                if (settled.compareAndSet(false, true)) {
                    shellServiceTagSeq++;
                    unbindUserServiceQuietly(args, this);
                    runOnUiThread(() -> done.done(null));
                }
            }

            @Override
            public void onBindingDied(ComponentName name) {
                onServiceDisconnected(name);
            }

            @Override
            public void onNullBinding(ComponentName name) {
                onServiceDisconnected(name);
            }
        };
        connHolder[0] = conn;
        mainHandler.postDelayed(bindTimeout, SHELL_BIND_TIMEOUT_MS);
        try {
            Shizuku.bindUserService(args, conn);
        } catch (Throwable t) {
            mainHandler.removeCallbacks(bindTimeout);
            if (settled.compareAndSet(false, true)) {
                shellServiceTagSeq++;
                print(getString(R.string.log_shizuku_bind_failed, String.valueOf(t.getMessage())),
                        Color.RED);
                done.done(null);
            }
        }
    }

    private static void unbindUserServiceQuietly(Shizuku.UserServiceArgs args,
            ServiceConnection conn) {
        if (conn == null) {
            return;
        }
        try {
            Shizuku.unbindUserService(args, conn, true);
        } catch (Throwable ignore) {
            // best effort
        }
    }

    private void runDirectShizukuProcessAsync(final String[] cmd, final Runnable onBeforeExec,
            final ShellDone done) {
        if (onBeforeExec != null) {
            onBeforeExec.run();
        }
        new Thread(() -> {
            String out = execShizukuRemoteProcess(cmd);
            runOnUiThread(() -> done.done(out));
        }).start();
    }

    private static String execShizukuRemoteProcess(String[] cmd) {
        Process proc = null;
        try {
            Method m = Shizuku.class.getDeclaredMethod(
                    "newProcess", String[].class, String[].class, String.class);
            m.setAccessible(true);
            proc = (Process) m.invoke(null, cmd, null, null);
            if (proc == null) {
                return null;
            }
            final Process p = proc;
            final ByteArrayOutputStream combined = new ByteArrayOutputStream();
            Thread errThread = new Thread(() -> drainStreamCapped(p.getErrorStream(), combined));
            errThread.start();
            drainStreamCapped(p.getInputStream(), combined);
            boolean finished = p instanceof ShizukuRemoteProcess
                    ? ((ShizukuRemoteProcess) p).waitForTimeout(4, TimeUnit.SECONDS)
                    : p.waitFor(4, TimeUnit.SECONDS);
            errThread.join(500);
            if (!finished) {
                p.destroy();
                return "[exit -1] timeout";
            }
            int code = p.exitValue();
            String s = combined.toString("UTF-8");
            return code == 0 ? s : s + "\n[exit " + code + "]";
        } catch (Throwable t) {
            return null;
        } finally {
            if (proc != null) {
                try {
                    proc.destroy();
                } catch (Throwable ignore) {
                    // best effort
                }
            }
        }
    }

    private static void drainStreamCapped(InputStream in, ByteArrayOutputStream out) {
        if (in == null) {
            return;
        }
        byte[] buf = new byte[4096];
        try {
            int n;
            while ((n = in.read(buf)) >= 0) {
                synchronized (out) {
                    if (out.size() < MAX_DIRECT_SHELL_OUTPUT) {
                        out.write(buf, 0, Math.min(n, MAX_DIRECT_SHELL_OUTPUT - out.size()));
                    }
                }
            }
        } catch (IOException ignore) {
            // stream closed
        }
    }

    private void cancelBinderWaitTimeout() {
        if (pendingBinderTimeout != null) {
            mainHandler.removeCallbacks(pendingBinderTimeout);
            pendingBinderTimeout = null;
        }
    }

    private void cancelLaunchWatchdog() {
        if (pendingLaunchWatchdog != null) {
            mainHandler.removeCallbacks(pendingLaunchWatchdog);
            pendingLaunchWatchdog = null;
        }
    }

    private boolean shizukuReady() {
        try {
            return Shizuku.pingBinder() && !Shizuku.isPreV11()
                    && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * The install went through but lost the Play mark: try once more, launching the
     * installer the other way. Current Android keeps the mark only when the shell starts
     * the installer; some Android 17 builds have that check inverted and keep it only
     * when an app without INSTALL_PACKAGES (UnknownAuto itself) does. Returns false if
     * the other way isn't available.
     */
    private boolean tryOtherPath(PackageInfo now) {
        if (!viaShell && !shizukuReady()) {
            return false; // the app path asks for its permission itself; the shell needs Shizuku
        }
        retried = true;
        installedBefore = now.lastUpdateTime;
        print(getString(viaShell ? R.string.log_dropped_mark_shell : R.string.log_dropped_mark_app),
                Color.rgb(0xB0, 0x60, 0x00));
        showBanner(getString(R.string.banner_one_more_step), Color.rgb(0xB0, 0x60, 0x00));
        if (!viaShell) {
            runViaShizuku();
        } else if (ensureInstallPermission()) {
            launchInstaller();
        }
        return true;
    }

    private SharedPreferences prefs() {
        return getSharedPreferences("unknownauto", MODE_PRIVATE);
    }

    /**
     * Prints the package installer's own log lines since the install began — the reason
     * an install was cancelled, blocked or lost its Play mark. Only the shell can read
     * other apps' logs, so this needs Shizuku.
     */
    private void printInstallerLog() {
        if (!shizukuReady()) {
            print(getString(R.string.log_start_shizuku_for_log));
            return;
        }
        String since = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
                .format(new Date(installStartedAt - 2000));
        // Package names are [A-Za-z0-9_.] only, so it is safe inside the quoted pattern.
        String pattern = INSTALLER_LOG + "| PackageManager *:.*(" + targetPackage
                + "|INSTALL_FAILED)";
        shell(new String[]{"/system/bin/sh", "-c", "logcat -d -t '" + since + "' | grep -E '"
                + pattern + "'"}, out -> {
            print(getString(R.string.log_installer_log_header));
            String[] lines = out == null ? new String[0] : out.trim().split("\n");
            int from = Math.max(0, lines.length - 80); // the outcome of both tries, if retried
            for (int i = from; i < lines.length; i++) {
                String l = lines[i];
                if (!l.isEmpty() && !l.startsWith("[exit ")) {
                    print(l.length() > 240 ? l.substring(0, 240) + "…" : l, Color.DKGRAY);
                }
            }
            if (lines.length == 0 || lines[0].isEmpty() || lines[0].startsWith("[exit ")) {
                print(getString(R.string.log_installer_log_empty));
            }
        });
    }

    /**
     * Log tags of the platform installer, and words of install failures and Play Protect.
     * The package manager is too chatty for its tag alone; printInstallerLog() adds its
     * lines only when they name the target package or a failure.
     */
    private static final String INSTALLER_LOG = " (InstallStart|InstallRepository|InstallStaging"
            + "|InstallInstalling|InstallLaunch|PackageInstaller|PackageInstallerSession) *:"
            + "|INSTALL_FAILED|VerifyApps|Play Protect";

    /** argv the shell runs: launch the system installer against our content URI, Play-tagged. */
    private String[] installerCommand(ComponentName installer) {
        String uri = ApkProvider.uriFor().toString();
        return new String[]{
                "/system/bin/am", "start",
                "-n", installer.flattenToString(),
                "-a", "android.intent.action.INSTALL_PACKAGE",
                "-d", uri,
                "-t", "application/vnd.android.package-archive",
                "--es", "android.intent.extra.INSTALLER_PACKAGE_NAME", VENDING,
                "--ez", "android.intent.extra.NOT_UNKNOWN_SOURCE", "true",
                "--ei", "android.intent.extra.INSTALL_REASON", "1",
                "--es", "android.intent.extra.REFERRER_NAME", "android-app://" + VENDING
        };
    }

    /**
     * The same launch as {@link #installerCommand}, as an Intent the shell starts for a
     * result. No URI-grant flag: the shell can't grant our URI (grantToInstallers did).
     */
    private Intent shellInstallIntent(ComponentName installer) {
        Intent in = new Intent(Intent.ACTION_INSTALL_PACKAGE);
        in.setComponent(installer);
        in.setDataAndType(ApkProvider.uriFor(), "application/vnd.android.package-archive");
        in.putExtra("android.intent.extra.INSTALLER_PACKAGE_NAME", VENDING);
        in.putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true);
        in.putExtra("android.intent.extra.INSTALL_REASON", 1);
        in.putExtra(Intent.EXTRA_REFERRER_NAME, "android-app://" + VENDING);
        in.putExtra(Intent.EXTRA_RETURN_RESULT, true);
        return in;
    }

    // --- split XAPK: install as root when the phone is rooted ---------------

    /**
     * Entry point for a split (multi-APK) XAPK. Picks the best path on a background thread:
     * <ol>
     *   <li><b>Rooted, Google Play present (full mark):</b> root creates the install session
     *       under Google Play's own account ({@code su <play-uid> -c 'pm install-create -i
     *       com.android.vending …'}), then writes the APKs and commits as root. Android
     *       records Play as BOTH the initiating and the installing package, so even a split
     *       projects in Android Auto. Writing and committing run as root because a session's
     *       owner can't stream an APK from a pipe (reverse mode is shell/root only), and the
     *       install source is fixed at create time, so committing as root doesn't change
     *       it.</li>
     *   <li><b>Rooted, no Play (or the above failed):</b> install as root with
     *       {@code pm install -i com.android.vending} ({@link #rootInstallScript}) —
     *       installer=Play, but initiating=com.android.shell, so a split won't project on
     *       API 30+ (installer=Play alone is enough on API &lt; 30).</li>
     *   <li><b>No root:</b> this app's own PackageInstaller session, no Play mark.</li>
     * </ol>
     */
    private void installSplitBundle() {
        if (bundle == null || bundle.apks.isEmpty()) {
            return;
        }
        final List<File> apks = new ArrayList<>(bundle.apks);
        splitInstall = true;
        viaShell = false;
        verifyPending = false; // these paths verify when they return, not via onResume
        installStartedAt = System.currentTimeMillis();
        print(getString(R.string.log_installing_apks, apks.size()));
        new Thread(() -> doSplitInstall(apks)).start();
    }

    /** Runs on a worker thread: probe root, then take the best path (see installSplitBundle). */
    private void doSplitInstall(final List<File> apks) {
        final String probe = Root.run("echo UA_ROOT_$(id -u)");
        if (probe == null || !probe.contains("UA_ROOT_0")) {
            final boolean denied = probe != null && probe.contains("UA_ROOT_");
            knownHasRoot = false;
            runOnUiThread(() -> {
                updateInstallButton();
                print(getString(denied ? R.string.log_root_denied_plain : R.string.log_no_root_plain),
                        Color.rgb(0xB0, 0x60, 0x00));
                showSplitNoRootDialog();
            });
            return;
        }
        knownHasRoot = true;
        updateInstallButton();
        final int vuid = vendingUid();
        if (vuid > 0) {
            runOnUiThread(() -> print(getString(R.string.log_installing_root_play)));
            final String out = Root.run(fullMarkScript(apks, vuid));
            runOnUiThread(() -> afterFullMark(apks, out));
        } else {
            runOnUiThread(() -> {
                print(getString(R.string.log_no_play_root_name_only), Color.rgb(0xB0, 0x60, 0x00));
                installSplitsRootPlain(apks);
            });
        }
    }

    /** Shows an explicit non-root choice: merge into 1 re-signed APK or install without Play mark. */
    private void showSplitNoRootDialog() {
        if (isFinishing() || isDestroyed() || bundle == null) {
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.dialog_split_noroot_title)
                .setMessage(R.string.dialog_split_noroot_body)
                .setPositiveButton(R.string.action_merge_re_sign,
                        (d, w) -> confirmAndStartMerge())
                .setNeutralButton(R.string.action_install_without_play_mark,
                        (d, w) -> installSplits())
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    /** Confirms local re-signing consequences before merging splits into a single APK. */
    private void confirmAndStartMerge() {
        if (isFinishing() || isDestroyed() || bundle == null
                || bundle.apks.size() < 2 || merging) {
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.dialog_merge_warn_title)
                .setMessage(R.string.dialog_merge_warn_body)
                .setPositiveButton(R.string.action_merge_confirm,
                        (d, w) -> startMergeAndInstall())
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    /** Merges unpacked split APKs offline into one locally signed APK and launches Play-marked install. */
    private void startMergeAndInstall() {
        if (bundle == null || bundle.apks.size() < 2 || merging) {
            return;
        }
        final List<File> apks = new ArrayList<>(bundle.apks);
        final boolean hasObbs = !bundle.obbs.isEmpty();
        final int minSdk = (stagedInfo != null && stagedInfo.applicationInfo != null)
                ? stagedInfo.applicationInfo.minSdkVersion : 26;
        merging = true;
        banner.setVisibility(View.GONE);
        updateInstallButton();
        print(getString(R.string.log_merging_splits, apks.size()));
        if (hasObbs) {
            print(getString(R.string.log_merge_obb_warning), Color.rgb(0xB0, 0x60, 0x00));
        }
        new Thread(() -> {
            File mergedOut = new File(getCacheDir(), ApkProvider.NAME);
            File tmpOut = new File(getCacheDir(), "merged.tmp.apk");
            try {
                SplitMerger.SignerKey key = SplitMerger.loadOrCreateDeviceKey();
                SplitMerger.mergeToSingleApk(apks, tmpOut, key, minSdk);
                if (mergedOut.exists() && !mergedOut.delete()) {
                    throw new IOException("Cannot replace " + mergedOut.getName());
                }
                if (!tmpOut.renameTo(mergedOut)) {
                    throw new IOException("Cannot move merged APK to " + mergedOut.getName());
                }
                runOnUiThread(() -> onMergeSuccess(mergedOut));
            } catch (Throwable t) {
                tmpOut.delete();
                runOnUiThread(() -> onMergeFailed(t));
            }
        }).start();
    }

    private void onMergeSuccess(File mergedOut) {
        if (isFinishing() || isDestroyed()) {
            merging = false;
            return;
        }
        merging = false;
        bundle = null;
        splitInstall = false;
        Xapk.deleteTree(new File(getCacheDir(), BUNDLE_DIR));
        print(getString(R.string.log_merge_done), Color.rgb(0x1B, 0x7A, 0x1B));
        if (!stageApk(mergedOut, false)) {
            updateInstallButton();
            return;
        }
        updateInstallButton();
        print(readyLine());
        retried = false;
        if (!preflight()) {
            return;
        }
        if (prefs().getBoolean(SHELL_KEEPS_MARK, true) && tryShizukuInstall()) {
            return;
        }
        if (ensureInstallPermission()) {
            launchInstaller();
        }
    }

    private void onMergeFailed(Throwable t) {
        if (isFinishing() || isDestroyed()) {
            merging = false;
            return;
        }
        merging = false;
        updateInstallButton();
        String label = stagedLabel != null ? stagedLabel
                : (targetPackage != null ? targetPackage : "APK");
        String msg = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
        showBanner(getString(R.string.banner_merge_failed, label), Color.RED);
        print(getString(R.string.log_merge_failed, msg), Color.RED);
    }

    /** uid of the Google Play app, or -1 if it isn't installed. */
    private int vendingUid() {
        try {
            return getPackageManager().getPackageUid(VENDING, 0);
        } catch (Throwable t) {
            return -1;
        }
    }

    /**
     * The full-mark root script: create the session as Google Play's uid (so Play is the
     * initiating package), then write each APK and commit as root — root may stream into and
     * commit another owner's session, and the install source stays as set at create time.
     * {@code --user 0} avoids a current-user lookup that Play's uid may not be allowed; it
     * assumes the owner user (true on an ordinary single-user phone, which is the use case).
     */
    private String fullMarkScript(List<File> apks, int vuid) {
        StringBuilder s = new StringBuilder();
        s.append("echo UA_ROOT_$(id -u)\n");
        s.append("SID=$(su ").append(vuid).append(" -c 'pm install-create --user 0 -i ")
                .append(VENDING)
                .append(" -r --install-reason 1' | sed -n 's/.*\\[\\([0-9]*\\)\\].*/\\1/p')\n");
        s.append("[ -z \"$SID\" ] && { echo UA_NOSID; exit 0; }\n");
        for (File f : apks) {
            s.append("cat ").append(Root.q(f.getAbsolutePath())).append(" | pm install-write -S ")
                    .append(f.length()).append(" $SID ").append(Root.q(f.getName()))
                    .append(" - 2>&1\n");
        }
        s.append("pm install-commit $SID 2>&1 && echo UA_OK || echo UA_FAIL\n");
        return s.toString();
    }

    /** Result of the full-mark attempt: success -> verify; failure -> installer-name-only root. */
    private void afterFullMark(List<File> apks, String out) {
        if (out == null || !out.contains("UA_ROOT_0")) {
            knownHasRoot = false;
            updateInstallButton();
            print(getString(R.string.log_root_denied_plain), Color.rgb(0xB0, 0x60, 0x00));
            showSplitNoRootDialog();
            return;
        }
        if (out.contains("UA_OK")) {
            print(getString(R.string.log_installed_root_play));
            verify();
            return;
        }
        print(getString(R.string.log_full_mark_fallback), Color.rgb(0xB0, 0x60, 0x00));
        printPmLines(out);
        installSplitsRootPlain(apks);
    }

    /** Fallback: install the splits as root with {@code pm install -i vending} (installer only). */
    private void installSplitsRootPlain(List<File> apks) {
        print(getString(R.string.log_installing_apks_root, apks.size()));
        new Thread(() -> {
            final String out = Root.run(rootInstallScript(apks));
            runOnUiThread(() -> afterRootInstall(apks, out));
        }).start();
    }

    /** Prints a root command's output, dropping our markers and empty lines. */
    private void printPmLines(String out) {
        if (out == null) {
            return;
        }
        for (String line : out.split("\n")) {
            String l = line.trim();
            if (!l.isEmpty() && !l.startsWith("UA_")) {
                print(l.length() > 240 ? l.substring(0, 240) + "…" : l, Color.DKGRAY);
            }
        }
    }

    /**
     * The script the plain-root fallback runs: create one install session named as Google
     * Play, write each APK into it, commit. Markers let afterRootInstall() tell "no root"
     * from "ran as root but failed".
     */
    private String rootInstallScript(List<File> apks) {
        StringBuilder s = new StringBuilder();
        s.append("echo UA_ROOT_$(id -u)\n");
        // Parse the session id from the "[12345]" the installer prints, not every digit in
        // the output — a warning line to stderr would corrupt a tr -dc '0-9' parse.
        s.append("sid=$(pm install-create -r -i ").append(VENDING)
                .append(" --install-reason 1 2>&1 | sed -n 's/.*\\[\\([0-9]*\\)\\].*/\\1/p')\n");
        s.append("[ -z \"$sid\" ] && { echo UA_FAIL; exit 0; }\n");
        for (File f : apks) {
            s.append("pm install-write $sid ").append(Root.q(f.getName())).append(' ')
                    .append(Root.q(f.getAbsolutePath())).append(" 2>&1\n");
        }
        s.append("pm install-commit $sid 2>&1 && echo UA_OK || echo UA_FAIL\n");
        return s.toString();
    }

    /** Handles the root install's output: no root -> fall back; else verify the result. */
    private void afterRootInstall(List<File> apks, String out) {
        if (out == null || !out.contains("UA_ROOT_0")) {
            boolean denied = out != null && out.contains("UA_ROOT_");
            print(getString(denied ? R.string.log_root_denied_ordinary
                    : R.string.log_no_root_ordinary), Color.rgb(0xB0, 0x60, 0x00));
            installSplits(); // app's own PackageInstaller session; shows Android's prompt
            return;
        }
        if (out.contains("UA_OK")) {
            print(getString(R.string.log_installed_apks_root, apks.size()));
            verify();
            return;
        }
        showBanner(getString(R.string.banner_root_install_failed, stagedLabel), Color.RED);
        print(getString(R.string.log_root_install_failed), Color.RED);
        for (String line : out.split("\n")) {
            String l = line.trim();
            if (l.isEmpty() || l.startsWith("UA_")) {
                continue;
            }
            print(l.length() > 240 ? l.substring(0, 240) + "…" : l, Color.DKGRAY);
        }
        verify(); // report the real state (usually: still not installed)
    }

    // --- split XAPK, no root: one PackageInstaller session (no Play mark) ----

    /**
     * Installs a split XAPK's APKs together in one PackageInstaller session; Android shows
     * its own install prompt. The system installer app takes a single APK only, so this
     * can't carry the Google Play mark; verify() says so.
     */
    private void installSplits() {
        if (bundle == null || !ensureInstallPermission()) {
            return;
        }
        final List<File> apks = new ArrayList<>(bundle.apks);
        final String pkg = targetPackage;
        // The result comes back to onActivityResult; only the system holds this sender.
        // Mutable, so the installer can fill in the status.
        Intent result = new Intent("com.mag.unknownauto.SESSION_RESULT").setPackage(getPackageName());
        int flags = PendingIntent.FLAG_UPDATE_CURRENT
                | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
        final IntentSender sender = createPendingResult(REQ_SESSION, result, flags).getIntentSender();
        splitInstall = true;
        viaShell = false;
        verifyPending = false; // the session reports its own result
        installStartedAt = System.currentTimeMillis();
        print(getString(R.string.log_writing_session, apks.size()));
        new Thread(() -> {
            PackageInstaller installer = getPackageManager().getPackageInstaller();
            int id = -1;
            try {
                PackageInstaller.SessionParams p = new PackageInstaller.SessionParams(
                        PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                p.setAppPackageName(pkg);
                p.setInstallReason(PackageManager.INSTALL_REASON_USER);
                long size = 0;
                for (File f : apks) {
                    size += f.length();
                }
                p.setSize(size);
                id = installer.createSession(p);
                try (PackageInstaller.Session session = installer.openSession(id)) {
                    for (File f : apks) {
                        try (InputStream in = new FileInputStream(f);
                             OutputStream out = session.openWrite(f.getName(), 0, f.length())) {
                            copy(in, out);
                            session.fsync(out);
                        }
                    }
                    session.commit(sender);
                }
                runOnUiThread(() -> print(getString(R.string.log_tap_install)));
            } catch (Exception e) {
                if (id >= 0) {
                    try {
                        installer.abandonSession(id);
                    } catch (Exception ignore) {
                        // already gone
                    }
                }
                final String why = String.valueOf(e.getMessage());
                runOnUiThread(() -> {
                    showBanner(getString(R.string.banner_session_write_failed, stagedLabel),
                            Color.RED);
                    print(getString(R.string.log_session_write_failed, why), Color.RED);
                });
            }
        }).start();
    }

    /** The session's progress: the prompt to show, then its outcome. */
    @SuppressWarnings("deprecation")
    private void onSessionResult(Intent data) {
        if (data == null || !splitInstall) {
            return;
        }
        int status = data.getIntExtra(PackageInstaller.EXTRA_STATUS,
                PackageInstaller.STATUS_FAILURE);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = data.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) {
                try {
                    startActivity(confirm);
                } catch (Exception e) {
                    print(getString(R.string.log_session_prompt_failed,
                            String.valueOf(e.getMessage())), Color.RED);
                }
            }
            return;
        }
        if (status == PackageInstaller.STATUS_SUCCESS) {
            print(getString(R.string.log_installed));
            verify();
            return;
        }
        String msg = data.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        boolean cancelled = status == PackageInstaller.STATUS_FAILURE_ABORTED;
        showBanner(getString(cancelled ? R.string.banner_not_installed_cancelled
                : R.string.banner_not_installed_refused, stagedLabel), Color.RED);
        String st = statusName(status);
        print(msg != null ? getString(R.string.log_install_status_msg, st, msg)
                : getString(R.string.log_install_status, st), Color.RED);
        if (!cancelled) {
            printInstallerLog();
        }
    }

    private String statusName(int status) {
        switch (status) {
            case PackageInstaller.STATUS_FAILURE_ABORTED: return getString(R.string.status_cancelled);
            case PackageInstaller.STATUS_FAILURE_BLOCKED: return getString(R.string.status_blocked);
            case PackageInstaller.STATUS_FAILURE_CONFLICT: return getString(R.string.status_conflict);
            case PackageInstaller.STATUS_FAILURE_INCOMPATIBLE: return getString(R.string.status_incompatible);
            case PackageInstaller.STATUS_FAILURE_INVALID: return getString(R.string.status_invalid);
            case PackageInstaller.STATUS_FAILURE_STORAGE: return getString(R.string.status_storage);
            default: return getString(R.string.status_failed);
        }
    }

    // --- XAPK expansion files (OBB) ------------------------------------------

    /**
     * Copies the XAPK's OBB files to Android/obb/&lt;package&gt;/ once the app is installed.
     * An app allowed to install apps may write there on current Android; where it may not,
     * the shell does it through Shizuku.
     */
    private void copyObbs() {
        if (bundle == null || bundle.obbs.isEmpty()) {
            return;
        }
        final List<Xapk.Obb> obbs = new ArrayList<>(bundle.obbs);
        final File root = new File(Environment.getExternalStorageDirectory(), "Android/obb");
        print(getResources().getQuantityString(R.plurals.log_copying_obbs,
                obbs.size(), obbs.size(), root.getPath(), targetPackage));
        new Thread(() -> {
            final List<Xapk.Obb> left = new ArrayList<>();
            for (Xapk.Obb o : obbs) {
                if (!copyObbDirect(o, root)) {
                    left.add(o);
                }
            }
            runOnUiThread(() -> {
                if (left.isEmpty()) {
                    print(getString(R.string.log_obbs_copied), Color.rgb(0x1B, 0x7A, 0x1B));
                } else {
                    copyObbsPrivileged(left, root);
                }
            });
        }).start();
    }

    /** Writes the OBB files Android refused us, as root if the phone is rooted, else Shizuku. */
    private void copyObbsPrivileged(final List<Xapk.Obb> obbs, final File root) {
        new Thread(() -> {
            final String out = Root.run(obbCopyScript(obbs, root));
            final boolean ok = out != null && out.contains("UA_ROOT_0") && out.contains("UA_OBB_OK");
            runOnUiThread(() -> {
                if (ok) {
                    print(getString(R.string.log_obbs_copied_root), Color.rgb(0x1B, 0x7A, 0x1B));
                } else if (shizukuReady()) {
                    copyObbsAsShell(obbs, root);
                } else {
                    print(getString(R.string.log_obbs_denied), Color.RED);
                }
            });
        }).start();
    }

    /** Script a root shell runs to place the expansion files under Android/obb/&lt;package&gt;/. */
    private String obbCopyScript(List<Xapk.Obb> obbs, File root) {
        StringBuilder s = new StringBuilder();
        s.append("echo UA_ROOT_$(id -u)\n");
        s.append("ok=1\n");
        for (Xapk.Obb o : obbs) {
            String dir = new File(root, o.pkg).getAbsolutePath();
            String dest = new File(new File(root, o.pkg), o.name).getAbsolutePath();
            s.append("mkdir -p ").append(Root.q(dir)).append(" && cp -f ")
                    .append(Root.q(o.file.getAbsolutePath())).append(' ').append(Root.q(dest))
                    .append(" || ok=0\n");
        }
        s.append("[ \"$ok\" = 1 ] && echo UA_OBB_OK || echo UA_OBB_FAIL\n");
        return s.toString();
    }

    /** Writes one OBB file itself; false if Android doesn't allow it. */
    private static boolean copyObbDirect(Xapk.Obb o, File root) {
        File dir = new File(root, o.pkg);
        File part = new File(dir, o.name + ".part");
        try {
            if (!dir.isDirectory() && !dir.mkdirs()) {
                return false;
            }
            try (InputStream in = new FileInputStream(o.file);
                 OutputStream os = new FileOutputStream(part)) {
                copy(in, os);
            }
            File out = new File(dir, o.name);
            if (out.exists() && !out.delete()) {
                part.delete();
                return false;
            }
            return part.renameTo(out);
        } catch (Exception e) {
            part.delete();
            return false;
        }
    }

    private void copyObbsAsShell(final List<Xapk.Obb> obbs, final File root) {
        withShell(s -> {
            StringBuilder failed = new StringBuilder();
            for (Xapk.Obb o : obbs) {
                String r;
                try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(o.file,
                        ParcelFileDescriptor.MODE_READ_ONLY)) {
                    r = s.copyIn(fd, new File(new File(root, o.pkg), o.name).getPath());
                }
                if (!"ok".equals(r)) {
                    failed.append("\n").append(o.name).append(": ").append(r);
                }
            }
            return failed.length() == 0 ? "ok" : failed.toString();
        }, out -> {
            if ("ok".equals(out)) {
                print(getString(R.string.log_obbs_copied_shizuku), Color.rgb(0x1B, 0x7A, 0x1B));
            } else {
                String reason = out != null ? out : getString(R.string.log_shizuku_failed_short);
                print(getString(R.string.log_obbs_copy_failed, reason), Color.RED);
            }
        });
    }

    // --- get Shizuku onto the phone (when it is not installed) --------------

    /** Downloads the latest official Shizuku APK and opens the installer for it. */
    private void installShizuku() {
        if (isShizukuInstalled()) {
            print(getString(R.string.log_shizuku_already_installed));
            return;
        }
        print(getString(R.string.log_downloading_shizuku));
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String url = latestShizukuApkUrl();
                    File out = new File(getCacheDir(), ApkProvider.SHIZUKU);
                    httpDownload(url, out);
                    final long kb = out.length() / 1024;
                    runOnUiThread(() -> {
                        print(getString(R.string.log_downloaded_shizuku, kb));
                        firePlainInstall(ApkProvider.SHIZUKU);
                    });
                } catch (final Throwable t) {
                    runOnUiThread(() -> {
                        print(getString(R.string.log_download_shizuku_failed,
                                String.valueOf(t.getMessage())), Color.RED);
                        print(getString(R.string.log_opening_shizuku_page));
                        openShizukuStore();
                    });
                }
            }
        }).start();
    }

    private String latestShizukuApkUrl() throws Exception {
        String body = httpGet("https://api.github.com/repos/RikkaApps/Shizuku/releases/latest");
        JSONArray assets = new JSONObject(body).getJSONArray("assets");
        for (int i = 0; i < assets.length(); i++) {
            JSONObject a = assets.getJSONObject(i);
            if (a.getString("name").toLowerCase().endsWith(".apk")) {
                return a.getString("browser_download_url");
            }
        }
        throw new IllegalStateException(getString(R.string.err_no_shizuku_apk));
    }

    private String httpGet(String url) throws Exception {
        HttpURLConnection c = open(url);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            copy(in, b);
            return b.toString("UTF-8");
        } finally {
            c.disconnect();
        }
    }

    private void httpDownload(String url, File out) throws Exception {
        HttpURLConnection c = open(url);
        try (InputStream in = c.getInputStream(); OutputStream os = new FileOutputStream(out)) {
            copy(in, os);
        } finally {
            c.disconnect();
        }
        if (out.length() <= 0) {
            throw new IllegalStateException(getString(R.string.err_empty_download));
        }
    }

    private HttpURLConnection open(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(true);
        c.setConnectTimeout(15000);
        c.setReadTimeout(60000);
        c.setRequestProperty("User-Agent", "UnknownAuto");
        c.setRequestProperty("Accept", "application/octet-stream, application/vnd.github+json");
        return c;
    }

    /** Opens the system installer for a downloaded APK (a plain install, no Play tag). */
    private void firePlainInstall(String name) {
        if (!ensureInstallPermission()) {
            return;
        }
        Uri uri = ApkProvider.uriFor(name);
        grantToInstallers(uri);
        Intent in = new Intent(Intent.ACTION_INSTALL_PACKAGE);
        in.setDataAndType(uri, "application/vnd.android.package-archive");
        in.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        in.putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true);
        try {
            startActivity(in);
            print(getString(R.string.log_tap_install_shizuku));
        } catch (Exception e) {
            print(getString(R.string.log_no_installer_handled, String.valueOf(e.getMessage())),
                    Color.RED);
        }
    }

    private void openShizukuStore() {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW,
                    Uri.parse("market://details?id=moe.shizuku.privileged.api")));
        } catch (Throwable t) {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW,
                        Uri.parse("https://github.com/RikkaApps/Shizuku/releases/latest")));
            } catch (Throwable ignore) {
                // nothing else to try
            }
        }
    }

    @Override
    protected void onDestroy() {
        cancelBinderWaitTimeout();
        cancelLaunchWatchdog();
        loader.shutdown();
        try {
            Shizuku.removeRequestPermissionResultListener(permListener);
            Shizuku.removeBinderReceivedListener(binderListener);
        } catch (Throwable ignore) {
            // best effort
        }
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(int req, int result, Intent data) {
        super.onActivityResult(req, result, data);
        if (req == REQ_SESSION) {
            onSessionResult(data);
            return;
        }
        if (req == REQ_PICK) {
            if (result == RESULT_OK && data != null && data.getData() != null) {
                final Uri uri = data.getData();
                clearStaged();
                loader.execute(() -> {
                    File f = copyUri(uri);
                    final boolean ok = f != null && stage(f);
                    runOnUiThread(() -> {
                        if (ok) {
                            // Load only: stage + enable the Install button, never install here.
                            banner.setVisibility(View.GONE);
                            print(readyLine());
                        }
                    });
                });
            }
            return;
        }
        if (req != REQ_INSTALL) {
            return;
        }
        if (result == RESULT_OK) {
            print(getString(R.string.log_installed));
        } else if (result == RESULT_FIRST_USER) {
            print(getString(R.string.log_install_failed_or_cancelled), Color.RED);
        }
        // Verification happens in onResume, once the install has settled.
    }

    // --- verification: reproduce Android Auto's rule -----------------------

    private void verify() {
        if (targetPackage == null) {
            return;
        }
        PackageInfo now = installedInfo(targetPackage);
        if (now == null) {
            showBanner(getString(R.string.banner_not_installed_details,
                    stagedLabel != null ? stagedLabel : targetPackage), Color.RED);
            printInstallerLog();
            return;
        }
        try {
            String initiating = null;
            String installer;
            if (Build.VERSION.SDK_INT >= 30) {
                InstallSourceInfo si = getPackageManager().getInstallSourceInfo(targetPackage);
                initiating = si.getInitiatingPackageName();
                installer = si.getInstallingPackageName();
            } else {
                installer = getPackageManager().getInstallerPackageName(targetPackage);
            }
            print("\ninitiatingPackageName = " + initiating);
            print("installerPackageName  = " + installer);
            boolean ok = androidAutoAccepts(initiating, installer, Build.VERSION.SDK_INT);
            String label = labelFor(targetPackage);
            if (ok) {
                showBanner(getString(R.string.banner_installed_ok, label),
                        Color.rgb(0x1B, 0x7A, 0x1B));
                toast(getString(R.string.toast_installed_ok, label));
                print(getString(R.string.log_aa_will_accept, targetPackage),
                        Color.rgb(0x1B, 0x7A, 0x1B));
                if (!splitInstall) {
                    prefs().edit().putBoolean(SHELL_KEEPS_MARK, viaShell).apply();
                }
                copyObbs();
            } else if (now.lastUpdateTime == installedBefore) {
                // Nothing was installed: what we read is the old (sideload) record.
                showBanner(getString(R.string.banner_was_not_installed_details, label), Color.RED);
                print(getString(R.string.log_nothing_installed_old_record, label,
                        String.valueOf(installer)), Color.RED);
                printInstallerLog();
            } else if (splitInstall) {
                // Expected: a session install can't carry the mark (see installSplits).
                showBanner(getString(R.string.banner_split_installed_no_mark, label),
                        Color.rgb(0xB0, 0x60, 0x00));
                print(getString(R.string.log_split_installed_no_mark, String.valueOf(installer)),
                        Color.rgb(0xB0, 0x60, 0x00));
                copyObbs();
            } else {
                print(getString(R.string.log_installed_without_mark,
                        String.valueOf(initiating), String.valueOf(installer)), Color.RED);
                String other = thirdPartyInstaller(initiating, installer);
                if (other != null) {
                    String who = other.isEmpty()
                            ? getString(R.string.third_party_installer_generic) : other;
                    String app = other.isEmpty()
                            ? getString(R.string.third_party_installer_your) : other;
                    print(getString(R.string.log_third_party_installer_hint, who, app),
                            Color.rgb(0xB0, 0x60, 0x00));
                }
                if (!retried && tryOtherPath(now)) {
                    return;
                }
                showBanner(getString(R.string.banner_installed_without_mark), Color.RED);
                if (!viaShell && !shizukuReady()) {
                    print(getString(R.string.log_start_shizuku_retry), Color.rgb(0xB0, 0x60, 0x00));
                }
                printInstallerLog();
                copyObbs();
            }
        } catch (PackageManager.NameNotFoundException e) {
            showBanner(getString(R.string.banner_pkg_not_installed, targetPackage), Color.RED);
        }
    }

    private String labelFor(String pkg) {
        try {
            PackageManager pm = getPackageManager();
            return pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
        } catch (Throwable t) {
            return stagedLabel != null ? stagedLabel : pkg;
        }
    }

    private void showBanner(String text, int color) {
        runOnUiThread(() -> {
            banner.setText(text);
            banner.setTextColor(color);
            banner.setVisibility(View.VISIBLE);
        });
        if (color == Color.RED) {
            revealDetails();
        }
    }

    private void revealDetails() {
        runOnUiThread(() -> {
            if (scroll != null && scroll.getVisibility() != View.VISIBLE) {
                scroll.setVisibility(View.VISIBLE);
                if (detailsSpacer != null) {
                    detailsSpacer.setVisibility(View.GONE);
                }
                if (detailsButton != null) {
                    detailsButton.setText(R.string.btn_hide_details);
                }
                scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
            }
        });
    }

    private void toast(String s) {
        runOnUiThread(() -> Toast.makeText(getApplicationContext(), s, Toast.LENGTH_LONG).show());
    }

    /** Drops any loaded APK and disables the Install button (e.g. after a failed load). */
    private void clearStaged() {
        cancelBinderWaitTimeout();
        cancelLaunchWatchdog();
        awaitingBinder = false;
        launchInFlight = false;
        verifyPending = false;
        sawPause = false;
        staged = null;
        stagedInfo = null;
        targetPackage = null;
        stagedLabel = null;
        bundle = null;
        merging = false;
        updateInstallButton();
    }

    private void updateInstallButton() {
        if (installButton == null) {
            return;
        }
        runOnUiThread(() -> {
            if (loadButton != null) {
                loadButton.setEnabled(!merging);
            }
            if (targetPackage != null) {
                installButton.setEnabled(!merging);
                String name = stagedLabel != null ? stagedLabel : targetPackage;
                installButton.setText(getString(
                        isSplit() ? R.string.btn_install_split : R.string.btn_install_aa, name));
            } else {
                installButton.setEnabled(false);
                installButton.setText(R.string.btn_install_empty);
            }
            if (mergeButton != null) {
                boolean offer = bundle != null
                        && SplitMerger.shouldOfferMerge(bundle.apks.size(), knownHasRoot);
                mergeButton.setVisibility(offer ? View.VISIBLE : View.GONE);
                mergeButton.setEnabled(!merging);
                mergeButton.setText(merging ? R.string.btn_merging_splits
                        : R.string.btn_merge_splits);
            }
        });
    }

    /**
     * The check Android Auto applies to a projected app's install source
     * (reconstructed from the Gearhead validator and the AA-Enabler diagnostic).
     * On API 30+ the initiating package must be Google Play or the system
     * package installer, never the adb shell, and the installing package must
     * be Google Play.
     */
    static boolean androidAutoAccepts(String initiating, String installer, int sdk) {
        if (sdk < 30) {
            return VENDING.equals(installer);
        }
        if (initiating == null || installer == null || "com.android.shell".equals(initiating)) {
            return false;
        }
        return VENDING.equals(installer)
                && (VENDING.equals(initiating) || initiating.contains("packageinstaller"));
    }

    // --- tiny UI -----------------------------------------------------------

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setFitsSystemWindows(true); // keep content below the status bar
        int pad = dp(16);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText(R.string.app_name);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText(R.string.app_subtitle);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        sub.setPadding(0, dp(2), 0, dp(12));
        root.addView(sub);

        banner = new TextView(this);
        banner.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        banner.setTypeface(null, Typeface.BOLD);
        banner.setPadding(0, dp(4), 0, dp(8));
        banner.setVisibility(View.GONE);
        root.addView(banner);

        // 1. Load — pick an APK or XAPK and stage it; does NOT install.
        loadButton = new Button(this);
        loadButton.setText(R.string.btn_load_apk);
        loadButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                Intent g = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                g.addCategory(Intent.CATEGORY_OPENABLE);
                // Android has no type for .xapk: the picker lists it as octet-stream.
                g.setType("*/*");
                g.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                        "application/vnd.android.package-archive",
                        "application/xapk-package-archive",
                        "application/octet-stream", "application/zip"});
                startActivityForResult(g, REQ_PICK);
            }
        });
        root.addView(loadButton, buttonParams(dp(4)));

        // 2. Install — installs the loaded APK; disabled until an APK is loaded.
        installButton = new Button(this);
        installButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (staged == null || targetPackage == null) {
                    print(getString(R.string.log_nothing_loaded), Color.rgb(0xB0, 0x60, 0x00));
                    return;
                }
                if (launchInFlight || merging) {
                    return;
                }
                banner.setVisibility(View.GONE);
                retried = false;
                triedViewFallback = false;
                hyperOsHintPrinted = false;
                splitInstall = false;
                if (!preflight()) {
                    return;
                }
                if (isSplit()) {
                    installSplitBundle();
                    return;
                }
                // Shell first (what current Android keeps the mark for), unless this phone
                // already showed that only the app path keeps it.
                if (prefs().getBoolean(SHELL_KEEPS_MARK, true) && tryShizukuInstall()) {
                    return;
                }
                if (ensureInstallPermission()) {
                    launchInstaller();
                }
            }
        });
        root.addView(installButton, buttonParams(dp(4)));

        // 2b. Merge splits into 1 re-signed APK (shown for split XAPK without root).
        mergeButton = new Button(this);
        mergeButton.setText(R.string.btn_merge_splits);
        mergeButton.setVisibility(View.GONE);
        mergeButton.setOnClickListener(v -> confirmAndStartMerge());
        root.addView(mergeButton, buttonParams(dp(4)));
        updateInstallButton();

        // Shizuku status / installer (phone-only path) — behaviour unchanged.
        Button shizuku = new Button(this);
        if (isShizukuInstalled()) {
            shizuku.setText(R.string.btn_shizuku_installed);
            shizuku.setEnabled(false);
        } else {
            shizuku.setText(R.string.btn_install_shizuku);
            shizuku.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    installShizuku();
                }
            });
        }
        root.addView(shizuku, buttonParams(dp(16)));

        // Technical details — hidden by default, revealed by the toggle below.
        detailsButton = new Button(this);
        detailsButton.setText(R.string.btn_show_details);
        root.addView(detailsButton, buttonParams(dp(16)));

        log = new TextView(this);
        log.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        log.setTextIsSelectable(true);
        log.setPadding(0, dp(4), 0, dp(4));
        scroll = new ScrollView(this);
        scroll.addView(log);
        scroll.setVisibility(View.GONE);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        lp.topMargin = dp(4);
        lp.bottomMargin = dp(8);
        root.addView(scroll, lp);

        // Keeps the support link at the bottom while the details are hidden.
        detailsSpacer = new View(this);
        root.addView(detailsSpacer, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        TextView support = new TextView(this);
        support.setText(R.string.support_kofi);
        support.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        support.setTextColor(Color.rgb(0xC0, 0x3A, 0x3A));
        support.setGravity(Gravity.CENTER);
        support.setPadding(0, dp(12), 0, dp(12)); // a comfortable tap target
        support.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(KOFI_URL)));
                } catch (Exception e) {
                    toast(KOFI_URL);
                }
            }
        });
        root.addView(support);

        detailsButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean show = scroll.getVisibility() != View.VISIBLE;
                scroll.setVisibility(show ? View.VISIBLE : View.GONE);
                detailsSpacer.setVisibility(show ? View.GONE : View.VISIBLE);
                detailsButton.setText(show ? R.string.btn_hide_details : R.string.btn_show_details);
                if (show) {
                    scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
                }
            }
        });

        setContentView(root);
    }

    /** Full-width button layout params with a top margin for even spacing. */
    private LinearLayout.LayoutParams buttonParams(int topMargin) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        p.topMargin = topMargin;
        return p;
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        log.setText("");
        handleIntent();
    }

    private void print(String s) {
        print(s, Color.DKGRAY);
    }

    private void print(String s, int color) {
        runOnUiThread(() -> {
            android.text.SpannableString ss = new android.text.SpannableString(s + "\n");
            ss.setSpan(new android.text.style.ForegroundColorSpan(color), 0, ss.length(), 0);
            log.append(ss);
            if (scroll != null && scroll.getVisibility() == View.VISIBLE) {
                scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
            }
        });
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }

    private static void copy(InputStream in, OutputStream out) throws java.io.IOException {
        byte[] buf = new byte[1 << 16];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        out.flush();
    }
}
