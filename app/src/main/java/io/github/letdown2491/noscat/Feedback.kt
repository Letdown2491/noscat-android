package io.github.letdown2491.noscat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast

// The app's two small ways to tell the user something happened, callable
// from any thread (both are main-thread APIs: a call from elsewhere is
// posted there).

private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

private fun onMainThread(block: () -> Unit) {
    if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
}

/** A toast; [long] for one with more to read. */
internal fun toast(context: Context, text: String, long: Boolean = false) {
    val app = context.applicationContext ?: context
    onMainThread { Toast.makeText(app, text, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show() }
}

/** Put text on the system clipboard ([label] names it to the system). */
internal fun copyToClipboard(context: Context, text: String, label: String = "Noscat") {
    val app = context.applicationContext ?: context
    onMainThread {
        app.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(label, text))
    }
}
