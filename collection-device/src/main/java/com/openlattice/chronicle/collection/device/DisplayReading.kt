package com.openlattice.chronicle.collection.device

/** The default display's full size, density and pixels per inch, read at one moment in its current rotation. */
public data class DisplayReading(
    val widthPixels: Int,
    val heightPixels: Int,
    val densityDpi: Int,
    /** `Display.getRotation()`: 0, 1, 2 or 3 quarter turns from the panel's natural orientation. */
    val rotation: Int,
    val xdpi: Float,
    val ydpi: Float,
)
