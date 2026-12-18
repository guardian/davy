package com.gu.davy.platform

import android.os.Handler
import android.os.Looper
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import java.io.Closeable

/** Reports when the app moves between the foreground and background. */
internal fun interface LifecycleSource {
    /** Calls the handlers on each transition until the returned [Closeable] is closed. */
    fun observe(onForeground: () -> Unit, onBackground: () -> Unit): Closeable
}

/**
 * Observes the whole app moving between the foreground and background via [ProcessLifecycleOwner].
 *
 * [Lifecycle] must be observed on the main thread,
 * but the creation of [com.gu.davy.Davy] can occur on any thread.
 *
 * N.b. [lifecycle] & [runOnMainThread] are passed as params to facilitate testing.
 */
internal class ProcessLifecycleSource(
    private val lifecycle: Lifecycle = ProcessLifecycleOwner.get().lifecycle,
    private val runOnMainThread: (() -> Unit) -> Unit = ::runOnMainThread,
) : LifecycleSource {

    override fun observe(onForeground: () -> Unit, onBackground: () -> Unit): Closeable {
        val observer = object : DefaultLifecycleObserver {
            private var hasStarted = false
            var isClosed = false

            override fun onStart(owner: LifecycleOwner) {
                // App cold starts aren't reported
                if (hasStarted) onForeground() else hasStarted = true
            }

            override fun onStop(owner: LifecycleOwner) = onBackground()
        }

        runOnMainThread {
            if (!observer.isClosed) lifecycle.addObserver(observer)
        }

        return Closeable {
            runOnMainThread {
                observer.isClosed = true
                lifecycle.removeObserver(observer)
            }
        }
    }

    private companion object {
        fun runOnMainThread(block: () -> Unit) {
            val mainLooper = Looper.getMainLooper()
            if (Looper.myLooper() == mainLooper) block() else Handler(mainLooper).post(block)
        }
    }
}
