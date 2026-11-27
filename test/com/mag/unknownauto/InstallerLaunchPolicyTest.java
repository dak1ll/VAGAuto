package com.mag.unknownauto;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class InstallerLaunchPolicyTest {

    @Test
    public void ordersGoogleThenAospThenMiuiThenOtherAndDeduplicates() {
        List<String> input = Arrays.asList(
                "com.oem.custominstaller",
                "com.miui.global.packageinstaller",
                "com.android.packageinstaller",
                "com.google.android.packageinstaller",
                "com.miui.global.packageinstaller",
                "com.miui.packageinstaller"
        );
        List<Integer> ordered = InstallerLaunchPolicy.orderInstallerIndices(input);
        assertEquals(Arrays.asList(3, 2, 1, 5, 0), ordered);
    }

    @Test
    public void emptyOrNullInstallerListReturnsEmptyOrder() {
        assertTrue(InstallerLaunchPolicy.orderInstallerIndices(Collections.emptyList()).isEmpty());
        assertTrue(InstallerLaunchPolicy.orderInstallerIndices(null).isEmpty());
    }

    @Test
    public void detectsAmStartErrorsAndSilentFailures() {
        assertTrue(InstallerLaunchPolicy.isShellLaunchOutputError(null));
        assertTrue(InstallerLaunchPolicy.isShellLaunchOutputError("   \n "));
        assertTrue(InstallerLaunchPolicy.isShellLaunchOutputError("Error type 3\n[exit 1]"));
        assertTrue(InstallerLaunchPolicy.isShellLaunchOutputError(
                "Warning: Activity not started, its current task has been brought to the front"));
        assertTrue(InstallerLaunchPolicy.isShellLaunchOutputError(
                "java.lang.SecurityException: Permission Denial: starting Intent"));
        assertTrue(InstallerLaunchPolicy.isShellLaunchOutputError(
                "Background activity launch blocked by policy"));
        assertTrue(InstallerLaunchPolicy.isShellLaunchOutputError(
                "Activity class {pkg/cls} does not exist.\n[exit 0]"));
    }

    @Test
    public void acceptsCleanAmStartOutput() {
        assertFalse(InstallerLaunchPolicy.isShellLaunchOutputError(
                "Starting: Intent { act=android.intent.action.INSTALL_PACKAGE "
                        + "dat=content://com.mag.unknownauto.apk/install.apk "
                        + "typ=application/vnd.android.package-archive "
                        + "cmp=com.google.android.packageinstaller/.InstallStart }\n"));
        assertFalse(InstallerLaunchPolicy.isShellLaunchOutputError(
                "Starting: Intent { cmp=com.miui.global.packageinstaller/.InstallStart }"));
    }

    @Test
    public void detectsXiaomiFamilyByManufacturerOrBrand() {
        assertTrue(InstallerLaunchPolicy.isXiaomiFamily("Xiaomi", "2412DPC0AG"));
        assertTrue(InstallerLaunchPolicy.isXiaomiFamily("Xiaomi", "POCO"));
        assertTrue(InstallerLaunchPolicy.isXiaomiFamily("Other", "Redmi"));
        assertFalse(InstallerLaunchPolicy.isXiaomiFamily("Google", "Pixel 9"));
    }
}
