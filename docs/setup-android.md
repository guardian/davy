# Setting up on Android

The Kotlin library supports Android 6.0 (API 23) or later. Apps that use it must compile against API 34 or later (`compileSdk = 34`), which AndroidX Startup, used by OkHttp and AndroidX Lifecycle, requires. Building Davy itself needs JDK 17 or later, such as the one bundled with Android Studio.

## Installation

Davy is published to Maven Central as `com.gu:davy`. Make sure your build uses Maven Central, as new Android projects do, then depend on it from your app module's `build.gradle.kts`, replacing `x.y.z` with the [latest version](https://central.sonatype.com/artifact/com.gu/davy):

```kotlin
dependencies {
    implementation("com.gu:davy:x.y.z")
}
```

The Android library and the Swift package share version numbers, so the same version sends the same requests on both platforms.

Davy's manifest adds the `INTERNET` permission to your app.

### Using an unreleased version

To try changes that aren't released yet, include Davy from a checkout of this repository as a [composite build](https://docs.gradle.org/current/userguide/composite_builds.html). In your `settings.gradle.kts`:

```kotlin
includeBuild("path/to/davy/Android")
```

Gradle then builds `com.gu:davy` from the checkout instead of downloading it.

## Creating the instance

Create one instance in your `Application` subclass's `onCreate` and keep it for the app's lifetime. Don't create it later, for example the first time a screen needs it: Android can start your app in the background to send pending events, which runs `onCreate` but no activities. See [Sending after the app closes](#how-it-behaves-on-android).

```kotlin
import android.app.Application
import com.gu.davy.Davy
import com.gu.davy.DavyConfiguration
import com.gu.davy.Event
import java.net.URI

class MyApplication : Application() {
    lateinit var telemetry: Davy
        private set

    override fun onCreate() {
        super.onCreate()
        telemetry = Davy(this, DavyConfiguration(
            endpoint = URI("https://api.example.com/events"),
            environment = if (BuildConfig.DEBUG) "debug" else "production",
        ))
        telemetry.log(Event.Breadcrumb("app_launched"))
    }
}
```

Register it in your manifest with `<application android:name=".MyApplication" …>`, then reach it from an activity with `(application as MyApplication).telemetry`, or provide it through your dependency injection. With Hilt, inject it into your `@HiltAndroidApp` class, for example `@Inject lateinit var telemetry: Davy`, so it's created in `onCreate`. `log` and `flush` can be called from any thread.

`onCreate` also runs when Android starts your app in the background, for example to send pending events or deliver a push notification, so an `app_launched` breadcrumb logged there counts those too. To count only launches the user sees, log it from your first activity instead.

## Showing the debug screen

Start `DavyDebugActivity` from a debug menu:

```kotlin
DavyDebugActivity.start(context, telemetry)
```

Or use `DavyDebugActivity.intent(context, telemetry)` to start it some other way, such as from a notification. It's built from Android's own widgets, so it adds no dependencies. See [Debugging events](debugging.md) for what it shows.

## How it behaves on Android

- **Backgrounding.** The app is in the background once none of its activities are started, as reported by AndroidX Lifecycle's `ProcessLifecycleOwner` up to about 700 ms after the last one stops; an activity being recreated, such as on rotation, doesn't count. Pending events are sent then. Android can suspend the app soon after, so this is best effort, and anything not sent is sent on the next launch.
- **Sending after the app closes.** If events are still pending when the app moves to the background or a send fails, Davy schedules a JobScheduler job that sends them once the device is online, after any retry delay or `Retry-After` pause, and cancels it once nothing is pending or sending stops. If the app's process has stopped, Android starts it in the background to run the job, which runs `Application.onCreate` but no activities, so the job uses the instance created there; without one, the events wait until the next launch. Android decides when the job runs, which can be hours later under Doze, and drops it if the device restarts or the user force-stops the app. The job runs silently, with no notification. Davy declares the `ACCESS_NETWORK_STATE` permission it needs, which Android grants automatically.
- **Manifest.** `ProcessLifecycleOwner` is set up at launch by AndroidX Startup, so keep its `InitializationProvider` and the `androidx.lifecycle.ProcessLifecycleInitializer` entry under it in your merged manifest. If you remove either, Davy can't tell when the app moves to the background: it doesn't send pending events or log `app_backgrounded` and `app_foregrounded` then, though events are still sent in batches, after the debounce interval, and on the next launch. Initializing `ProcessLifecycleInitializer` yourself instead doesn't work: Lifecycle throws an `IllegalStateException` unless Startup ran it at launch.
- **Storage.** Pending events are stored in `davy` in the app's no-backup files directory, from `Davy.defaultStorageDirectory(context)`, so they're never backed up. If you set `storageDirectory`, choose a directory in `noBackupFilesDir` too, since Davy can't exclude other directories from Auto Backup.
- **Coroutines.** `flushAndWait()` and `debugSnapshot()` are `suspend` functions, and the block passed to `measure` can suspend when called from a coroutine. Davy itself doesn't use kotlinx.coroutines, though AndroidX Lifecycle depends on it.
- **Stopping.** `close()` stops an instance, for example at the end of a test. Its pending events stay on disk.
- **Invalid names.** With `onInvalidEventName = InvalidEventNameAction.CRASH`, `log` throws an `IllegalArgumentException`.
- **Exceptions.** `log(exception, name)` records the exception's class name under `error_type`. In builds minified with R8, your own exception classes are renamed unless you keep their names.
- **Cookies.** Davy uses a separate OkHttp client with cookies disabled. It does not use a process-wide `java.net.CookieHandler`.
- **Session data.** `app_version` and `build` are the app's `versionName` and `versionCode`. `os` is `android`, `os_version` is padded to three parts, such as `15.0.0`, and `device_model` is the model name, such as `Pixel 9`.
- **Diagnostics.** Errors' diagnostics use the same keys as on Apple platforms with Android's values. See [Diagnostics](backend.md#diagnostics).

## Example app

`Android/example` is an app that owns one instance in its `Application` subclass, logs events from buttons, sends them when it moves to the background, and opens the debug screen from **Debug Events**. Its configuration sets every option, with a comment explaining each one.

To run it, open the `Android` folder in Android Studio, choose the **example** run configuration and a device, and click **Run**. Or, from the command line, run `./gradlew :example:installDebug` in the `Android` folder.

Debug builds send events to the [test server](development.md#trying-the-clients-against-a-server) at `http://localhost:8080/events`. To see events arrive, start the server. The emulator or device reaches it at `localhost` through `adb reverse tcp:8080 tcp:8080`, which Android forgets whenever the emulator restarts or the device reconnects, so every debug build runs it on each connected emulator and device for you. If you connect one after building, run it yourself. Debug builds allow plain HTTP to `localhost` only. Without the server, requests fail and events stay pending, which shows how failures and retries appear in the debug screen. Watch them in Logcat with the `Davy` tag. Release builds use a placeholder endpoint; replace it with your own.
