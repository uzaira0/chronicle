package com.openlattice.chronicle.collection.device;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.util.DisplayMetrics;
import android.view.Display;

final class DefaultDisplay {
    private DefaultDisplay() {}

    static DisplayReading read(Context context) {
        DisplayManager manager = context.getSystemService(DisplayManager.class);
        Display display = manager == null ? null : manager.getDisplay(Display.DEFAULT_DISPLAY);
        if (display == null) return null;

        // A background worker needs the panel's logical extent and physical DPI, not an activity window.
        DisplayMetrics metrics = new DisplayMetrics();
        display.getRealMetrics(metrics);
        return new DisplayReading(metrics.widthPixels, metrics.heightPixels, metrics.densityDpi,
                display.getRotation(), metrics.xdpi, metrics.ydpi);
    }
}
