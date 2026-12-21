package com.openlattice.chronicle.services.upload;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;

final class InstallerSource {
    private InstallerSource() {}

    static String installingPackage(Context context) throws PackageManager.NameNotFoundException {
        PackageManager packages = context.getPackageManager();
        String name = context.getPackageName();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return packages.getInstallSourceInfo(name).getInstallingPackageName();
        }
        return packages.getInstallerPackageName(name);
    }
}
