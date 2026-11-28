package com.thor.controls;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Every app on the device that has a launcher icon. Call off the UI thread. */
final class AppCatalog {
    private AppCatalog() { }

    static final class App {
        final String packageName;
        final String label;

        App(String packageName, String label) {
            this.packageName = packageName;
            this.label = label;
        }
    }

    static List<App> launchableApps(Context context) {
        PackageManager pm = context.getPackageManager();
        Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<App> apps = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (ResolveInfo info : pm.queryIntentActivities(launcher, 0)) {
            if (info.activityInfo == null) continue;
            String pkg = info.activityInfo.packageName;
            if (pkg.equals(context.getPackageName()) || !seen.add(pkg)) continue;
            apps.add(new App(pkg, label(pm, pkg)));
        }
        apps.sort((a, b) -> {
            int byName = a.label.compareToIgnoreCase(b.label);
            return byName != 0 ? byName : a.packageName.compareTo(b.packageName);
        });
        return apps;
    }

    /** The app's name, or null when it is not installed. */
    static String labelOrNull(PackageManager pm, String pkg) {
        try {
            ApplicationInfo info = pm.getApplicationInfo(pkg, 0);
            CharSequence name = pm.getApplicationLabel(info);
            return name == null || name.length() == 0 ? pkg : name.toString();
        } catch (PackageManager.NameNotFoundException e) {
            return null;
        }
    }

    private static String label(PackageManager pm, String pkg) {
        String name = labelOrNull(pm, pkg);
        return name == null ? pkg : name;
    }
}
