package com.mag.unknownauto;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Pure-Java heuristics for ordering system package installers and detecting failed
 * shell {@code am start} launches across Android 10–17 and OEM skins such as HyperOS.
 */
final class InstallerLaunchPolicy {

    static final String GOOGLE_INSTALLER = "com.google.android.packageinstaller";
    static final String AOSP_INSTALLER = "com.android.packageinstaller";
    static final String MIUI_INSTALLER = "com.miui.packageinstaller";
    static final String MIUI_GLOBAL_INSTALLER = "com.miui.global.packageinstaller";

    private InstallerLaunchPolicy() {
    }

    static int rankForInstallerPackage(String pkg) {
        if (GOOGLE_INSTALLER.equals(pkg)) {
            return 0;
        }
        if (AOSP_INSTALLER.equals(pkg)) {
            return 1;
        }
        if (MIUI_GLOBAL_INSTALLER.equals(pkg) || MIUI_INSTALLER.equals(pkg)) {
            return 2;
        }
        return 3;
    }

    /**
     * Returns indices into {@code packages} ordered by preference (Google → AOSP → MIUI → other),
     * deduplicating by package name while preserving resolve order on rank ties.
     */
    static List<Integer> orderInstallerIndices(List<String> packages) {
        List<Integer> unique = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        if (packages == null) {
            return unique;
        }
        for (int i = 0; i < packages.size(); i++) {
            String pkg = packages.get(i);
            if (pkg != null && !pkg.isEmpty() && seen.add(pkg)) {
                unique.add(i);
            }
        }
        unique.sort((a, b) -> Integer.compare(
                rankForInstallerPackage(packages.get(a)),
                rankForInstallerPackage(packages.get(b))));
        return unique;
    }

    /**
     * Returns true when {@code am start} output indicates the launch was refused,
     * delivered without opening UI, or failed with a non-zero exit status.
     */
    static boolean isShellLaunchOutputError(String out) {
        if (out == null) {
            return true;
        }
        String trimmed = out.trim();
        if (trimmed.isEmpty()) {
            return true;
        }
        String low = trimmed.toLowerCase(Locale.US);
        return low.contains("[exit ")
                || low.startsWith("error")
                || low.contains("\nerror")
                || low.contains("error:")
                || low.contains("error type")
                || low.contains("exception")
                || low.contains("permission denial")
                || low.contains("not started")
                || low.contains("warning:")
                || low.contains("background activity")
                || low.contains("does not exist")
                || low.contains("unable to resolve")
                || low.contains("aborted")
                || low.contains("blocked");
    }

    static boolean isXiaomiFamily(String manufacturer, String brand) {
        return containsIgnoreCase(manufacturer, "xiaomi")
                || containsIgnoreCase(brand, "xiaomi")
                || containsIgnoreCase(brand, "redmi")
                || containsIgnoreCase(brand, "poco");
    }

    private static boolean containsIgnoreCase(String value, String needle) {
        return value != null && value.toLowerCase(Locale.US).contains(needle);
    }
}
