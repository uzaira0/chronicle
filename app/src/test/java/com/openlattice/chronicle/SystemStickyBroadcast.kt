package com.openlattice.chronicle

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowInstrumentation
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/**
 * Publishes [intent] as a sticky broadcast held by the system, the way a device always holds
 * `ACTION_BATTERY_CHANGED`. Robolectric publishes none by itself. An app sends no sticky broadcasts (Android deprecated
 * `Context.sendStickyBroadcast`), so this writes the intent straight into Robolectric's instrumentation, which is what
 * the shadowed `sendStickyBroadcast` does: it stores the intent for later `registerReceiver(null, filter)` calls and
 * delivers it to the receivers registered now, from the application's base context.
 */
internal fun publishSystemStickyBroadcast(context: Context, intent: Intent) {
    val baseContext = generateSequence(context) { (it as? ContextWrapper)?.baseContext }.last()
    val instrumentation = Shadow.extract<ShadowInstrumentation>(ShadowInstrumentation.getInstrumentation())
    ReflectionHelpers.callInstanceMethod<Unit>(
        instrumentation,
        "sendStickyBroadcast",
        ClassParameter.from(Intent::class.java, intent),
        ClassParameter.from(Context::class.java, baseContext),
    )
}
