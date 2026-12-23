# Changelog

## 0.4.2 - 2026-12-24

- Errors kept on the device while it could not reach the server are sent while the app runs: they are tried again every minute until none is left, not only at the next start or after the next error that goes through. Reports the server refuses for good are dropped and the others kept, as before; each keeps its event id and the time it happened.

## 0.4.1 - 2026-12-24

- No false freeze (ANR) reports while the app starts. The freeze watch begins once the app has drawn its first frame; before that the app has no screen to freeze, and loading it (several seconds in a debug build, or on a slow phone) was reported as an ANR on every start.
- Nothing is reported while a debugger is attached: a breakpoint stops the main thread on purpose.
- Freezes while the app is on screen are reported as before. When no screen ever comes up (a process that only runs in the background), the watch does not start; ANRs that Android itself records are still reported at the next launch. A timeout under 1 second is raised to 1 second.

## 0.4.0 - 2026-12-22

- Every error report says what it is: a crash, a freeze (ANR), an error or a warning. Abrova Trace shows them apart.
- `captureException` takes an optional `level`. Report a handled exception as a warning with `AbrovaTrace.captureException(e, level = MessageLevel.WARNING)`; without `level` it is reported as an error, as before. From Java: `AbrovaTrace.captureException(e, null, extra, tags, MessageLevel.WARNING, null)`.

## 0.3.3 - 2026-12-04

- Calling `init` again with another configuration now applies it (key, release, environment, server, on or off) instead of being ignored. The crash handler reports with the configuration in use, and reports nothing once the SDK is turned off.

## 0.3.2 - 2026-11-30

- Logging can start on any thread. The first log line from a background thread crashed the app.
- A wrong key or setting turns the SDK off and says why in the log, instead of `build()` throwing.
- Native crashes are read in apps built with R8 too (the report was unreadable), with the signal in the title.
- An uncaught exception has its own message as the title (it was "Uncaught exception in thread: …").
- ANR reports carry breadcrumbs, the user, the session and tags.
- Extras and tags can be set from any thread while an error is reported; a log line written during a flush is not lost.
- A hang a little longer than the timeout is found (one of 5 to 10 seconds could be missed).
- WorkManager, which the SDK did not use, is no longer a dependency. Release apps built with Android Gradle Plugin 9 stopped at launch ("Failed to create an instance of class androidx.work.impl.WorkDatabase").

## 0.3.1 - 2026-11-30

- An error the server could not take (408, 429, 5xx) is kept and sent later, as an offline error is.
- Documentation comments: performance data has a free monthly amount.

## 0.3.0 - 2026-11-14

- Release health: the SDK reports one session per app launch, and a new one after 30 minutes in the background. A session that ends in a crash is reported as crashed, so Abrova Trace shows crash-free sessions and crash-free users for each release. On by default; turn it off with `enableReleaseHealth(false)`.
- Errors carry the id of the session they happened in.

## 0.2.4 - 2026-10-28

- A crash that Android records twice for the same process (seen with a native abort in Flutter apps: once as a native crash, once as a JVM crash) is reported once, as the native crash.

## 0.2.3 - 2026-10-06

- One hang is one ANR report. Before, a report was sent every `anrTimeoutMs` while the main thread stayed blocked.
- No false ANR reports after a crash while the system's crash dialog is open.
- A report that is sent again is counted once: every error carries an `event_id` that stays the same on each attempt.

## 0.2.2 - 2026-10-05

- Crashes on the main thread are now reported.
- A crash report that cannot be delivered is kept on the device and sent on the next launch.
- A Java or Kotlin crash that was already reported is no longer reported again as a native crash (Android 11+).
- `enableOfflineStorage` works: errors that cannot be sent while offline are kept (up to 100) and sent later.

## 0.2.0 - 2026-10-05

First public release.

- Automatic reporting of uncaught Java and Kotlin exceptions and ANRs.
- Native crash reports on Android 11 and later, sent on the next app launch.
- `captureException` and `captureMessage` for handled errors and messages, with user ID, tags and extra data.
- Breadcrumbs: automatic for activity navigation and app foreground/background, plus your own.
- Batched logging with six levels, from trace to fatal.
- OkHttp interceptors for HTTP breadcrumbs, HTTP error reports and request timing.
- Performance spans for your own operations with `trackOperation`.
