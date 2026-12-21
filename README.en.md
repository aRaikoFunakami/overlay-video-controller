# Controlling an unmodified YouTube app from another app and playing it in sync on two devices

[日本語](README.md)

I ran a technical experiment: control the unmodified YouTube and Disney+ apps, installed from Google Play, from a separate Android app I wrote, and make two tablets play the same video in sync from the same scene. The app uses only public Android APIs. No root, no adb.

![Synchronized playback on two devices](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/sync-youtube.gif)

Screen recordings of a Pixel Tablet (sender, left) and a Galaxy Tab S5e (receiver, right). When you tap a video in the YouTube list, a dialog for choosing the playback device is inserted, which YouTube would not normally show. Choosing "Galaxy Tab S5e" in that dialog starts playback on both devices.

![Screen flow](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/screen-flow.png)

Normally, tapping a video card in the YouTube list starts playback on that device right away. This app receives the tap before it reaches YouTube and inserts a chooser between the list and the player. YouTube's own screen flow is unchanged; the chooser is simply drawn on top of YouTube. Choosing "Play on this device" (この端末で再生) plays the video on this device as usual. Choosing another device sends the video URL to that device and starts playback on both. (The figure and the app's UI are in Japanese.)

Videos of the two devices side by side, filmed with a camera:

YouTube ([open on YouTube](https://youtu.be/skFwb6G0fPU)):

<iframe width="560" height="315" src="https://www.youtube.com/embed/skFwb6G0fPU" title="YouTube video player" frameborder="0" allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share" referrerpolicy="strict-origin-when-cross-origin" allowfullscreen></iframe>

Disney+ ([open on YouTube](https://youtu.be/6Vk5fZwb9YI)):

<iframe width="560" height="315" src="https://www.youtube.com/embed/6Vk5fZwb9YI" title="YouTube video player" frameborder="0" allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share" referrerpolicy="strict-origin-when-cross-origin" allowfullscreen></iframe>

The APK is on the [Releases](https://github.com/aRaikoFunakami/overlay-video-controller/releases/tag/v0.1) page (no build needed; see "[Try it yourself](#try-it-yourself)"). License: MIT.

The source code is at [aRaikoFunakami/overlay-video-controller](https://github.com/aRaikoFunakami/overlay-video-controller) on GitHub. The app code is the Kotlin files in [`app/src/main/java/dev/overlaycontroller/`](https://github.com/aRaikoFunakami/overlay-video-controller/tree/main/app/src/main/java/dev/overlaycontroller), and the code shown here is excerpted from them.

This assumes you have written an Android app in Kotlin. Official casting (Google Cast), iOS, Android TV and Android Automotive are out of scope.

## Android APIs for controlling another app

These are the four Android APIs that can be used to control a video app from another app. All except `Intent` become available once the user grants them in Settings.

| API | What it can do | Permission needed |
|---|---|---|
| `AccessibilityService` | Read other apps' UI trees, press UI elements, intercept taps (`TouchInteractionController`, API 33+), take screenshots | Accessibility |
| `NotificationListenerService` + `MediaSessionManager.getActiveSessions` | Get a `MediaController` for another app's media session; play, pause, `seekTo`; read playback state and position | Notification access |
| `Intent` (`ACTION_VIEW`) | Open a video URL in the video app | None |
| `TYPE_APPLICATION_OVERLAY` | Draw a chooser or control bar on top of the video app | Display over other apps |

A UI tree represents the UI elements on screen (buttons, text, and so on) as a tree of parent-child relationships. An accessibility service can read other apps' UI trees and send actions such as clicks to individual elements (`AccessibilityNodeInfo.performAction`). A media session is how video and music apps report their playback state to the OS and accept play/pause from outside. The play buttons in notifications and on the lock screen also control the app through it.

adb's `input` and `am` can also control video apps, but only on a device connected to a PC. I required that the app work just by installing a downloaded APK, so the app itself does not use adb. I used adb only for installing and measuring during development.

## Architecture

Sender and receiver run the same APK. The sender handles choosing the video and the control bar; the receiver handles receiving and playback.

```mermaid
flowchart LR
  subgraph S["Sender (Pixel Tablet / Android 17)"]
    YT1["YouTube / Disney+"]
    Hook["HookService<br/>Accessibility"]
    MA1["MediaAccess<br/>Notification access"]
    OV["Chooser / control bar<br/>TYPE_APPLICATION_OVERLAY"]
  end
  subgraph R["Receiver (Galaxy Tab S5e / Android 9)"]
    RS["ReceiverService<br/>TCP 47300"]
    PS["PressService<br/>Accessibility"]
    MA2["MediaAccess<br/>Notification access"]
    YT2["YouTube / Disney+"]
  end
  Hook -- "Intercept taps<br/>Press UI elements" --> YT1
  Hook --> OV
  MA1 -- "MediaController" --> YT1
  OV -- "LAN (discovered via NSD)<br/>URL, clock sync, PREP, START" --> RS
  RS -- "Open URL via Intent" --> YT2
  RS --> MA2
  MA2 -- "MediaController" --> YT2
  PS -- "Press the play button<br/>(Disney+)" --> YT2
```

Devices find each other with NSD (`NsdManager`, which finds devices and services by name on the same LAN) and send commands over TCP, one per line. Commands include: open a URL, clock sync (`?`, answered with the peer's time), `PREP position` (pause and move to that position), and `START time` (start playing at that time).

Here is what happens from choosing a video in YouTube on the sender to playback starting on both devices. The following sections walk through the APIs and implementation for each step in this order.

1. When you tap a video card on the sender, `HookService` receives the tap before YouTube does and shows the chooser ([Section 1](#1-intercepting-taps-on-video-cards)).
2. Behind the chooser, `HookService` operates YouTube's share sheet to read the video URL. When a destination is chosen, it sends the URL to the receiver, which opens YouTube with an `Intent` ([Section 2](#2-reading-the-video-url-from-the-screen-and-opening-it-on-another-device)).
3. Play, pause and seek are sent to YouTube on both devices with `MediaController`, and playback positions are read back ([Section 3](#3-the-video-controller)).
4. The clocks are synchronized, both devices are paused at the same position, and playback starts at the same moment ([Section 4](#4-synchronized-playback-on-two-devices)).

For Disney+, parts of steps 2 and 4 differ from YouTube ([Disney+](#disney)).

Components in the diagram and the corresponding source files:

| Component | File |
|---|---|
| `HookService` (tap interception, getting the URL) | [HookService.kt](https://github.com/aRaikoFunakami/overlay-video-controller/blob/main/app/src/main/java/dev/overlaycontroller/HookService.kt); identifying video cards in [Cards.kt](https://github.com/aRaikoFunakami/overlay-video-controller/blob/main/app/src/main/java/dev/overlaycontroller/Cards.kt) |
| Chooser | [Overlay.kt](https://github.com/aRaikoFunakami/overlay-video-controller/blob/main/app/src/main/java/dev/overlaycontroller/Overlay.kt) |
| Control bar | [ControlPanel.kt](https://github.com/aRaikoFunakami/overlay-video-controller/blob/main/app/src/main/java/dev/overlaycontroller/ControlPanel.kt) |
| `MediaAccess`, control via `MediaController`, starting sync | [Media.kt](https://github.com/aRaikoFunakami/overlay-video-controller/blob/main/app/src/main/java/dev/overlaycontroller/Media.kt) |
| Clock sync | [Clock.kt](https://github.com/aRaikoFunakami/overlay-video-controller/blob/main/app/src/main/java/dev/overlaycontroller/Clock.kt) |
| `ReceiverService` (receiving, validating accepted URLs) | [ReceiverService.kt](https://github.com/aRaikoFunakami/overlay-video-controller/blob/main/app/src/main/java/dev/overlaycontroller/ReceiverService.kt), [Link.kt](https://github.com/aRaikoFunakami/overlay-video-controller/blob/main/app/src/main/java/dev/overlaycontroller/Link.kt) |
| `PressService` (pressing Disney+ buttons) | [Press.kt](https://github.com/aRaikoFunakami/overlay-video-controller/blob/main/app/src/main/java/dev/overlaycontroller/Press.kt) |

## 1. Intercepting taps on video cards

In YouTube, tapping a video card in the list starts playback on that device immediately. To show the chooser first, the tap on the card has to be received before YouTube gets it. Here, "intercepting" means receiving a tap before it reaches the app and passing it on to the app only when needed.

Android 13 (API 33) added `TouchInteractionController` to `AccessibilityService`. When an accessibility service requests touch exploration mode (the mode TalkBack uses: it reads out the element under your finger and presses it on double tap), finger movements arrive at the service as `MotionEvent`s before reaching the video app. Calling `requestDelegating()` passes that gesture through unchanged to the app underneath.

When the finger touches down (`ACTION_DOWN`), the service checks the UI tree to see whether a video card is under the finger. If not, it delegates immediately, so scrolling and buttons work as usual. If it is a card, the service holds the gesture, and when the finger lifts (`ACTION_UP`) it shows the chooser instead of letting the video app react.

Source: [HookService.kt](https://github.com/aRaikoFunakami/overlay-video-controller/blob/main/app/src/main/java/dev/overlaycontroller/HookService.kt)

```kotlin
// HookService.kt (excerpt, logging removed)
private fun setHooking(on: Boolean) {
    if (on == hooking) return
    hooking = on
    serviceInfo = serviceInfo.apply {
        flags = if (on) flags or AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE
        else flags and AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE.inv()
    }
    // Has no effect unless registered after requesting touch exploration
    if (on) controller.registerCallback(mainExecutor, callback) else { controller.unregisterAllCallbacks(); if (!picking) close() }
}

private fun onTouch(e: MotionEvent) {
    when (e.actionMasked) {
        MotionEvent.ACTION_DOWN -> {
            downX = e.rawX; downY = e.rawY
            if (overlay != null) return delegate("own screen")
            val hit = cardAt(downX.toInt(), downY.toInt())
            if (hit == null) { delegate("not a card"); return }
            held = hit
            takeShot() // used as the chooser's background
            main.postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
        }
        MotionEvent.ACTION_MOVE ->
            if (held != null && hypot(e.rawX - downX, e.rawY - downY) > slop) delegate("finger moved")
        MotionEvent.ACTION_POINTER_DOWN -> if (held != null) delegate("two fingers")
        MotionEvent.ACTION_UP -> {
            main.removeCallbacks(longPress)
            held?.let { showChooser(it.first, it.second) }
            held = null
        }
    }
}

private fun delegate(reason: String) {
    main.removeCallbacks(longPress)
    held = null
    if (controller.state != TouchInteractionController.STATE_TOUCH_INTERACTING) return
    runCatching { controller.requestDelegating() }
}
```

`cardAt` finds the video card under the finger in the UI tree, `overlay` is the chooser currently shown, and `slop` is the distance after which the finger counts as moved (`ViewConfiguration.scaledTouchSlop`). `longPress` calls `delegate` once the long-press timeout passes, so long presses go straight to the video app's menu.

When the callback was registered in `onServiceConnected`, the standard touch exploration kept running and swallowed every touch. Registering it after requesting touch exploration made the events arrive at this callback.

Interception is enabled only while a target video app is in the foreground. It is also off while the keyboard is shown: during touch exploration the keyboard switches to the same input method as TalkBack, and ordinary taps could not type.

Taps sent with adb's `input tap` did not go through this interception. It has to be tested with a real finger.

## 2. Reading the video URL from the screen and opening it on another device

When another device is chosen in the chooser, that device opens the same video. The URL for this is read from the sender's screen.

The UI tree of a video card contains the title and duration, but no video ID or URL. However, choosing "Share" from the card's menu shows the URL in the preview of Android's share sheet. So the chooser is made opaque to hide what is behind it, and behind it the accessibility service presses the menu, then Share, reads the preview text, and closes the share sheet.

```mermaid
sequenceDiagram
  participant F as Finger
  participant H as HookService
  participant O as Chooser
  participant A as YouTube
  participant C as Share sheet
  F->>H: Tap and release a card
  H->>O: Show (hides what's behind)
  H->>A: ACTION_CLICK on the card's menu
  H->>A: ACTION_CLICK on "Share"
  A->>C: Open share sheet
  H->>C: Read content_preview_text
  H->>C: Close with GLOBAL_ACTION_BACK
  F->>O: Choose destination
  O->>O: Send the URL that was read
```

Source: [HookService.kt](https://github.com/aRaikoFunakami/overlay-video-controller/blob/main/app/src/main/java/dev/overlaycontroller/HookService.kt)

```kotlin
// HookService.kt (excerpt)
val text = windows.firstNotNullOfOrNull { w ->
    w.root?.findAccessibilityNodeInfosByViewId("com.android.intentresolver:id/content_preview_text")?.firstOrNull()?.text
}?.toString()
```

On a Pixel Tablet I tried this 10 times per app and got the URL every time. The time from tap to URL was 849–1056 ms for YouTube and 986–1758 ms for TVer. Most of it is waiting for the menu and share sheet open animations. I could not shorten it, so the app starts reading as soon as the chooser appears, overlapping it with the time the person takes to choose a destination.

I did not get the URL from the share button on the player screen, because that would start playback on the sender.

The receiver opens the received URL with an `ACTION_VIEW` `Intent`. YouTube ignored an `Intent` with the same URL as the previous one and did not reopen it, so a query parameter with a different value is added each time.

Source: [ReceiverService.kt](https://github.com/aRaikoFunakami/overlay-video-controller/blob/main/app/src/main/java/dev/overlaycontroller/ReceiverService.kt)

```kotlin
// ReceiverService.kt
fun videoIntent(link: String): Intent {
    val yt = Uri.parse(link).host?.contains("youtube") == true
    val uri = Uri.parse(link).let { u -> if (yt) u.buildUpon().appendQueryParameter("oc", "${System.currentTimeMillis()}").build() else u }
    return Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).apply { if (yt) putExtra("force_fullscreen", true) }
}
```

## 3. The video controller

Once the video is open on both devices, play, pause and seek are sent to YouTube on each, and playback positions are read. This is the foundation for synchronized playback in Section 4.

An app with notification access can pass its own `NotificationListenerService` to `MediaSessionManager.getActiveSessions` and get the list of other apps' media sessions. With the `MediaController` from that list, it sends play, pause and `seekTo`, and reads the playback state and position.

Source: [Media.kt](https://github.com/aRaikoFunakami/overlay-video-controller/blob/main/app/src/main/java/dev/overlaycontroller/Media.kt)

```kotlin
// Media.kt
fun player(c: Context): MediaController? = runCatching {
    c.getSystemService(MediaSessionManager::class.java)
        .getActiveSessions(ComponentName(c, MediaAccess::class.java))
        .pickPlayer()
}.getOrNull()

fun PlaybackState.positionNow(): Long =
    if (state == PlaybackState.STATE_PLAYING) position + ((SystemClock.elapsedRealtime() - lastPositionUpdateTime) * playbackSpeed).toLong()
    else position
```

`MediaAccess` is this app's `NotificationListenerService`, passed to `getActiveSessions` as proof of the permission. `pickPlayer` picks the session of a supported video app (YouTube, Disney+, etc.) from the list.

YouTube reports the position only when the state changes (play, pause, seek). The displayed position is computed from the reported position and the time of the report (`lastPositionUpdateTime`).

Using this, I drew a translucent control bar on top of the video app. The GIF below shows pause, play, −10 s and +60 s pressed in that order on the Pixel's control bar. Since the two devices are in sync, the Galaxy follows.

![Control bar](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/control-bar.gif)

Playback speed cannot be changed. Sending `setPlaybackSpeed` to YouTube's session did not change the speed.

## 4. Synchronized playback on two devices

Using the controls from Section 3, playback on both devices starts from the same position at the same moment. The goal is to keep the on-screen offset between the two devices within 1/60 s (about 17 ms).

### Sync the clocks and call play() at an agreed time

```mermaid
sequenceDiagram
  participant P as Sender
  participant G as Receiver
  P->>G: ? (100 times)
  G-->>P: Receiver's System.nanoTime
  P->>G: OFFSET (clock difference)
  P->>G: PREP position
  Note over P,G: pause and seekTo on both
  Note over P,G: Wait for loading (YouTube 1.5 s, Disney+ 3 s)
  P->>G: START shared time (1 s later)
  Note over P,G: play() on both at that time
```

Clock sync follows the same idea as NTP. The peer's clock is assumed to be read at the midpoint of the round trip, so the error is at most half the round-trip time. Of the 100 samples, the one with the shortest round trip is used.

Source: [Clock.kt](https://github.com/aRaikoFunakami/overlay-video-controller/blob/main/app/src/main/java/dev/overlaycontroller/Clock.kt)

```kotlin
// Clock.kt (excerpt)
val samples = (1..n).map {
    val t0 = System.nanoTime()
    out.write("?\n".toByteArray())
    val peer = inp.readLine().toLong()
    val t2 = System.nanoTime()
    Thread.sleep(10) // Wi-Fi delays come in bursts, so spread samples over about a second
    ClockSample(offsetNs = peer - (t0 + t2) / 2, rttNs = t2 - t0)
}.sortedBy { it.rttNs }
```

Wi-Fi delays can come in bursts, so the 100 samples are taken 10 ms apart, spread over about one second. The count was not determined by measurement. In 4 trials with a Pixel Tablet and a Galaxy Tab S5e on the same Wi-Fi, the shortest round trip was 3.1–4.1 ms, so the clock error is within 2 ms.

After `PREP`, while waiting for loading, the sender keeps sending `?` every 20 ms on the same connection. This is because once, after the connection had been idle for 3 seconds, a `START` took 6 seconds to reach the Galaxy (presumably due to Wi-Fi power saving). Setting the start time 1 second ahead also leaves margin for `START` to arrive. That 1 second was not determined by measurement either.

To start, the device sleeps until 20 ms before the shared time, then busy-waits until the time and calls `play()`. `Thread.sleep` can return later than requested, so only the last part is a busy-wait. The 20 ms is a chosen margin.

Source: [Media.kt](https://github.com/aRaikoFunakami/overlay-video-controller/blob/main/app/src/main/java/dev/overlaycontroller/Media.kt)

```kotlin
// Media.kt (excerpt)
val target = sharedNs - SyncClock.offsetNs // start time converted to this device's System.nanoTime
val wait = target - System.nanoTime() - 20_000_000
if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
while (System.nanoTime() < target) { /* spin */ }
yt.transportControls.play()
```

`SyncClock.offsetNs` is the difference from the sender's clock found by clock sync (0 on the sender).

Both devices called `play()` within 0.2 ms of the scheduled time. Even so, in the first version the screens were 129–175 ms apart (Pixel ahead). I believe this is because the time from calling `play()` to the video actually moving differs between devices. I did not measure that time itself.

### Measuring the on-screen offset

The position reported by `MediaController` does not match the frame actually on screen, so I recorded the screens themselves to measure the offset.

1. Overlay the shared, clock-synced time on both screens.
2. Play a test video with a burned-in timecode on both devices in sync.
3. Record both screens with scrcpy.
4. In each frame of the recordings, OCR the video timecode and the shared time, and compare "video position − shared time" between the two devices.

A 60 fps video on a 60 Hz display, so the offset comes in steps of one frame (about 17 ms). The script is [tools/scripts/frame_skew.py](https://github.com/aRaikoFunakami/overlay-video-controller/blob/main/tools/scripts/frame_skew.py); usage is in the comment at the top of the file. The test video is a 60 fps YouTube video with a timecode ([Xs4H1zfSYRQ](https://www.youtube.com/watch?v=Xs4H1zfSYRQ)). The shared-time overlay and the measurement sync start are triggered by debug broadcasts sent from adb (protected by `android.permission.DUMP`, so they can only be sent from the adb shell). The commands are in the comment at the top of [ReceiverService.kt](https://github.com/aRaikoFunakami/overlay-video-controller/blob/main/app/src/main/java/dev/overlaycontroller/ReceiverService.kt).

### Results (YouTube)

Conditions: sender Pixel Tablet (Android 17), receiver Galaxy Tab S5e (Android 9), same Wi-Fi, test video with timecode. Values are Pixel − Galaxy; positive means the Pixel is ahead.

| How playback started | Time paused before playing | On-screen offset |
|---|---|---|
| First version (3 s loading wait) | about 4 s | +93 to +144 ms (6 runs) |
| Realign with the seek bar during sync | about 2.5 s | −69 to +62 ms (5 runs) |
| 1.5 s wait, starting from a video already playing | about 2.5 s | −11 to +46 ms (4 runs) |
| 1.5 s wait, starting right after opening the video | about 2.5 s | +104 to +198 ms (3 runs) |

At first I saw a difference: "right after starting sync the devices are off, but after a seek during sync they line up." I changed the conditions that differ between starting and seeking one at a time and measured.

| Suspected cause | Condition changed | Offset | Verdict |
|---|---|---|---|
| Starting right after opening the video | Start from a video already playing | +103, +127 ms | Offset remained, so no |
| Start position | Start at 0:30, 1:00, 2:00; seek to 0:30, 2:00, 4:00 | Start: +93 to +144 ms regardless of position; seek: −69 to +62 ms | Split by start vs. seek, not by position, so no |
| Seek distance | Pause and resume at the same spot (distance 0) | +86, +134 ms | Offset even at distance 0, so no |
| Time paused before playing | Shorten the start wait from 3 s to 1.5 s (pause from about 4 s to about 2.5 s) | +14, +46 ms | Became as small as after a seek |

I picked the last candidate because one difference remained: about 4 s paused when starting versus about 2.5 s when seeking. The Galaxy's audio output goes into standby 3 seconds after sound stops (confirmed `Standby delay ns=3000000000` with `dumpsys`). To start playback, the audio output first has to wake from standby. YouTube presents video in sync with audio, so I infer that a device slow to wake its audio output also delays the video. I did not measure the wake-up time.

Based on this, I shortened YouTube's loading wait from 3 s to 1.5 s. Starting from a video already playing now gives values close to the ~17 ms goal (+17 ms, −11 ms). Starting right after opening the video is still off by 100–200 ms. I also tried briefly playing just before the start to wake the audio output, but it did not reduce the offset. The cause is unknown.

If one device pauses or seeks during sync, the sender detects it from the media session's state changes and position jumps, and redoes `PREP` and `START` on both devices.

## Disney+

For Disney+, opening the video on the receiver (Section 2) and measuring the offset (Section 4) differ from YouTube.

![Disney+ synchronized playback (6 seconds cut from a camera recording)](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/disney-sync.gif)

Opening a Disney+ link with an `Intent` only gets as far as the title's page. So the receiver's accessibility service (`PressService`) looks in the UI tree for the same episode row the sender tapped (e.g. "Season 1, Episode 5") or the play button, and presses it with `ACTION_CLICK`. The episode list on the title page does not appear in the UI tree until it is near the screen, so the service scrolls the list while searching. `PressService` does not intercept taps, so it also works on the Android 9 receiver.

Disney+'s player screen shows up black in screenshots and screen recordings. The GIF above is camera footage. To measure the offset, I used the accessibility service to read the moment the seconds digit of the player's time display changes and recorded it against the shared time. The medians of 2 runs were 149 ms and 161 ms (Pixel ahead). The position reported by Disney+'s media session sometimes disagreed with the time display by several hundred ms on the Galaxy, so it could not be used to check the offset.

## Try it yourself

Tested environment:

- Sender: Android 13 or later (tap interception needs API 33). Tested on a Pixel Tablet (Android 17).
- Receiver: Android 9 or later. Tested on a Galaxy Tab S5e (Android 9).
- Both devices on the same Wi-Fi.
- The YouTube app on both devices. For Disney+, the Disney+ app on both devices and a signed-in subscription.
- The device language set to Japanese. The app's UI is in Japanese, and finding UI elements by text only works with Japanese (see [Limitations](#limitations-of-this-approach)).

Caution:

This app is a prototype to confirm that a video app can be controlled from another app. Many bugs remain. Known ones:

- YouTube Shorts are not supported for synchronized playback or the control bar. They are only opened on the receiver.
- With Disney+, the chooser sometimes does not appear when you tap a title.
- Ads and autoplay of the next video are not supported. Behavior when an ad plays has not been checked.
- Playback speed cannot be changed.
- If the video app's UI changes, identifying video cards and getting the URL will stop working.

Before granting permissions, here is what each one allows:

- Granting Accessibility lets this app read everything on screen and control other apps. The confirmation screen says so too.
- "Allow restricted settings" lets you grant that permission to this app, which was not installed from Play.
- Granting notification access lets the app read all notifications. This app uses it only to get media sessions, but that is the scope of the permission.
- While receiving, the app accepts connections from devices on the same LAN on TCP port 47300. There is no peer verification (no pairing or authentication). It only accepts https URLs on fixed hosts such as YouTube.

When you are done, uninstalling the app removes all of these permissions.

Install the same APK on both devices. Download `overlay-video-controller-0.1.apk` from [Releases](https://github.com/aRaikoFunakami/overlay-video-controller/releases/tag/v0.1).

The screenshots below are from devices set to Japanese. The English labels in parentheses are the Android equivalents and may differ slightly by device; quoted Japanese labels are this app's own UI.

### Sender (Pixel Tablet, Android 17)

Open the downloaded APK in the Files app.

![Downloads list](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/setup-pixel-01-downloads.png)

When asked whether to allow installs from this app, choose "Only this time".

![Allow installs](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/setup-pixel-02-allow-files.png)

Tap "Install".

![Install](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/setup-pixel-03-install.png)

Open the app. When asked for notification permission, choose "Allow". The three permissions the app needs are then shown as 未許可 (not granted).

![App screen (not granted)](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/setup-pixel-04-app-not-granted.png)

Since Android 13, apps not installed from Play have settings such as Accessibility marked as "restricted settings". On the Pixel with Android 17, "Display over other apps" was restricted too, and turning on the switch was denied.

![Access denied](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/setup-pixel-05-overlay-denied.png)

Open Settings → Apps → Overlay Controller, and choose "Allow restricted settings" from the ⋮ menu at the top right. Enter your screen lock PIN when asked (that screen shows up black in screenshots, so it is not shown here).

![Allow restricted settings](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/setup-pixel-06-allow-restricted.png)

Go back to the app, tap 他のアプリの上に表示 (display over other apps), and turn the switch on.

![Display over other apps](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/setup-pixel-07-overlay-on.png)

Tap 通知へのアクセス (notification access) and allow Overlay Controller.

![Notification access](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/setup-pixel-08-notification-access.png)

Tap ユーザー補助 (Accessibility) and open "Overlay Controller 番組選択" under "Downloaded apps".

![Accessibility list](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/setup-pixel-09-accessibility-list.png)

When you turn on the switch, you are asked whether to allow full control of the device. Choose "Allow".

![Allow full control](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/setup-pixel-10-full-control.png)

Setup is done when all three show 許可済み (granted). To also receive on the sender, tap 停止中 (stopped) to switch it to 受信中 (receiving).

![Granted](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/setup-pixel-11-receiving.png)

### Receiver (Galaxy Tab S5e, Android 9)

In My Files, go to Internal storage → Download, open the APK, and open it with "Package installer". Play Protect recommends a scan; tap "Scan app".

![Play Protect](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/setup-galaxy-01-play-protect-scan.png)

When it says the app is safe, tap "Install".

![App is safe](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/setup-galaxy-02-play-protect-safe.png)

Open the app, tap 他のアプリの上に表示 (display over other apps), and turn on "Allow permission" under "Appear on top".

![Appear on top](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/setup-galaxy-03-floating.png)

Tap 通知へのアクセス (notification access) and allow "Overlay Controller 同期再生".

![Notification access](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/setup-galaxy-04-notification-access.png)

For Disney+, turn on Settings → Accessibility → Installed services → "Overlay Controller 同期再生の操作". Not needed for YouTube only.

![Sync playback control service](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/setup-galaxy-05-press-service.png)

In the app, tap 停止中 (stopped) to switch it to 受信中 (receiving).

![Receiving](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/setup-galaxy-06-receiving.png)

### Run it

In YouTube on the sender, search for "Sintel Open Movie" and tap the card for "Sintel - Open Movie by Blender Foundation" ([eRsGyueVLvQ](https://www.youtube.com/watch?v=eRsGyueVLvQ)) with your finger. In the chooser, check that この端末でも同時に再生 (also play on this device) is on, and choose the receiver. Playback starts on both devices and the control bar appears on the sender.

If it does not work, check the following. The app's ログ (log) also shows what happened.

- The chooser does not appear and playback just starts: is the sender's accessibility service "Overlay Controller 番組選択" on? Are you tapping a card in a YouTube list (Home or search results)? Taps are not intercepted while the keyboard is shown.
- The receiver does not appear in the chooser: are both devices on the same Wi-Fi? Is the receiver set to 受信中 (receiving)? If it still does not appear, enter the IP address shown at the top of the receiver's app screen into 手動の送信先 (manual destination) in the sender's app.
- The video opens on the receiver but synchronized playback does not start: is notification access granted on both devices?
- With Disney+, the receiver does not go past the title page: is the receiver's accessibility service ("Overlay Controller 同期再生の操作" on Android 9) on?

To build it yourself, use the JDK bundled with Android Studio and run:

```
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
./gradlew :app:assembleDebug
```

## Limitations of this approach

### Apps that cannot be controlled from outside at all

I tried the same approach with TVer and Prime Video, but could neither read the playback position nor seek.

| App | Open via link | Pause / play | Read position | Seek |
|---|---|---|---|---|
| TVer | Yes | By pressing on-screen buttons | No | No |
| Prime Video | Yes | Yes | No | No |

TVer does not create a media session. Its seek bar is a custom UI element with neither a role nor a value, and it could not be moved from the accessibility service either. Prime Video does create a media session, but the position it reports bounces between about 0 and 3 seconds regardless of the actual playback position, and it does not report the duration. It ignored `seekTo`. I looked for other routes within public APIs but found none. Synchronized playback requires being able to read the position and seek, so it cannot be built for these two apps.

### UI analysis per app, redone whenever the UI changes

Both getting the URL and pressing buttons are written to match each app's screen layout. Examples of what the app currently depends on:

- The share sheet preview's resource ID `com.android.intentresolver:id/content_preview_text`
- YouTube's card menu button description その他の操作 ("More actions"), 共有 ("Share") in the menu, and the miniplayer close button `com.google.android.youtube:id/modern_miniplayer_close`
- TVer's シェア ("Share") in the long-press menu, and さらに表示 ("Show more") after it
- Disney+'s share button `com.disney.disneyplus:id/detailShareButton`, the episode list `detailRecyclerView`, the episode row description シーズン1、第5話、… ("Season 1, Episode 5, …"), and the play button text

The parts that search by text only match when the device language is Japanese. When an app update changes resource IDs, wording, or screen order, the UI tree for that app has to be examined again and the affected parts rewritten.

### Sync offset also needs per-app countermeasures

The fix that worked for YouTube (keeping the paused time under 3 seconds) did not work for Disney+. With Disney+, a 1.5 s loading wait made the offset larger, so it stays at 3 s. For Disney+ the time to load the new position matters: realigning by seeking on the Pixel gave a +332 ms offset.

I also built a correction that automatically closes the offset during playback, but removed it. Every 5 seconds it compared the two devices' positions and paused the one ahead for the amount of the offset. The first correction reduced the offset from 156 ms to 72 ms. As it continued, the pauses grew: 152 ms, 173 ms, 386 ms. When YouTube is paused and resumed, its reported position is off by 170–390 ms. The values used for correction were corrupted by the correction itself, so it diverged. Now the app only logs how many times it judged a correction necessary.

The offset comes from device-side factors, such as audio output standby, combined with video-app-side factors, such as how loading and position reporting work. The latter differ per app and the app internals are not visible, so the only way is to measure and investigate one at a time. The cause of the 100–200 ms offset when starting YouTube sync right after opening a video is still unknown.
