# YouTube を改変せずに外部のアプリから操作し2 台で同期再生する

[English](README.en.md)

Google Play からインストールした改変なしの YouTube と Disney+ アプリを、別に作った Android アプリから操作し、2 台のタブレットで同じ場面から同期再生させる技術検証を行いました。作成したアプリは公開されている Android API のみ利用し、root化、adb などは使用していません。

![2 台の同期再生](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/sync-youtube.gif)

左が Pixel Tablet（送信側）、右が Galaxy Tab S5e（受信側）の画面録画です。YouTube の一覧で動画を押すと、通常なら表示されない再生するデバイスを選択するダイアログが挿入され表示されます。そのダイアログで「Galaxy Tab S5e」を選ぶと 2 台で再生が始まります。

![画面遷移](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/screen-flow.png)

YouTube アプリの通常の挙動では、一覧の番組カードを押すと、すぐにその端末で再生が始まります。このアプリは、そのタップを YouTube に届く前に受け取り、一覧と再生画面の間に選択画面を差し込みます。YouTube の画面遷移はそのままで、選択画面は YouTube の上に重ねて表示しているだけです。「この端末で再生」を選ぶと、ふだんどおりこの端末で再生します。「別の端末」を選ぶと、動画の URL をその端末へ送り、2 台で再生を始めます。

カメラで 2 台を並べて撮った動画です。

YouTube（[YouTube で開く](https://youtu.be/skFwb6G0fPU)）:

<iframe width="560" height="315" src="https://www.youtube.com/embed/skFwb6G0fPU" title="YouTube video player" frameborder="0" allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share" referrerpolicy="strict-origin-when-cross-origin" allowfullscreen></iframe>

Disney+（[YouTube で開く](https://youtu.be/6Vk5fZwb9YI)）:

<iframe width="560" height="315" src="https://www.youtube.com/embed/6Vk5fZwb9YI" title="YouTube video player" frameborder="0" allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share" referrerpolicy="strict-origin-when-cross-origin" allowfullscreen></iframe>

APK は [Releases](https://github.com/aRaikoFunakami/overlay-video-controller/releases/tag/v0.1) に置いています（ビルド不要、手順は「[実際に確認してみる](#実際に確認してみる)」）。ライセンスは MIT です。

ソースコードは GitHub の [aRaikoFunakami/overlay-video-controller](https://github.com/aRaikoFunakami/overlay-video-controller) にあります。アプリのコードは [`app/src/main/java/dev/overlaycontroller/`](https://github.com/aRaikoFunakami/overlay-video-controller/tree/main/app/src/main/java/dev/overlaycontroller) の Kotlin のファイルで、記事に載せたコードはそこからの抜粋です。

Android アプリを Kotlin で書いたことがある読者を想定しています。公式のキャスト（Google Cast）、iOS、Android TV と Android Automotive は扱いません。

## 外部のアプリから操作するための Android API

動画アプリを外部のアプリから操作するために使える Android の API は次の 4 つです。`Intent` 以外は、ユーザーが設定画面で許可すると使えます。

| API | できること | 必要な許可 |
|---|---|---|
| `AccessibilityService`（ユーザー補助） | 他のアプリの UI ツリーを読む、 UI 要素を押す、タップを横取りする（`TouchInteractionController`、API 33 以上）、スクリーンショット | ユーザー補助 |
| `NotificationListenerService` + `MediaSessionManager.getActiveSessions` | 他のアプリのメディアセッションから `MediaController` を作り、再生・一時停止・`seekTo`、再生状態と位置の読み取り | 通知へのアクセス |
| `Intent`（`ACTION_VIEW`） | 動画の URL を動画アプリで開く | なし |
| `TYPE_APPLICATION_OVERLAY` | 動画アプリの上に選択画面や操作バーを重ねる | 他のアプリの上に重ねて表示 |

UI ツリーは、画面に出ているボタンや文字などの UI 要素を、親子関係の木の形で表したものです。ユーザー補助のサービスは、他のアプリの UI ツリーを読み、 UI 要素ごとにクリックなどの操作を送れます（`AccessibilityNodeInfo.performAction`）。メディアセッションは、動画や音楽のアプリが再生状態を OS に知らせ、外部からの再生・一時停止を受け付けるための仕組みです。通知やロック画面に出る再生ボタンも、これを通して動画アプリを操作しています。

adb の `input` や `am` でも動画アプリは操作できますが、PC とつないだ端末でしか使えません。ダウンロードした APK を入れるだけで動くことを条件にしたので、アプリ本体では adb を使っていません。adb は開発中のインストールと計測にだけ使いました。

## 全体の構成

送信側と受信側は同じ APK です。送信側では番組の選択と操作バーを、受信側では受信と再生を受け持ちます。

```mermaid
flowchart LR
  subgraph S["送信側（Pixel Tablet / Android 17）"]
    YT1["YouTube / Disney+"]
    Hook["HookService<br/>ユーザー補助"]
    MA1["MediaAccess<br/>通知へのアクセス"]
    OV["選択画面・操作バー<br/>TYPE_APPLICATION_OVERLAY"]
  end
  subgraph R["受信側（Galaxy Tab S5e / Android 9）"]
    RS["ReceiverService<br/>TCP 47300"]
    PS["PressService<br/>ユーザー補助"]
    MA2["MediaAccess<br/>通知へのアクセス"]
    YT2["YouTube / Disney+"]
  end
  Hook -- "タップの横取り<br/>UI 要素を押す" --> YT1
  Hook --> OV
  MA1 -- "MediaController" --> YT1
  OV -- "LAN（NSD で発見）<br/>URL・時計合わせ・PREP・START" --> RS
  RS -- "Intent で URL を開く" --> YT2
  RS --> MA2
  MA2 -- "MediaController" --> YT2
  PS -- "再生ボタンを押す<br/>（Disney+）" --> YT2
```

端末は NSD（`NsdManager`、同じ LAN の中で機器やサービスを名前で探す仕組み）で見つけ、TCP で 1 行ずつ命令を送ります。命令は、URL を開く、時計合わせ（`?` に相手の時刻で答える）、`PREP 位置`（止めてその位置へ）、`START 時刻`（その時刻に再生）などです。

送信側の YouTube で番組を 1 本選んでから、2 台で再生が始まるまでの流れは次のとおりです。以降の章は、この順に、それぞれの段階で使う API と実装を説明します。

1. 送信側で番組カードを指で押すと、`HookService` がそのタップを YouTube より先に受け取り、選択画面を出す（[1 章](#1-番組カードのタップを横取りする)）。
2. 選択画面の裏で、`HookService` が YouTube の共有画面を操作して動画の URL を読む。送り先が選ばれたら URL を受信側へ送り、受信側は `Intent` で YouTube を開く（[2 章](#2-動画の-url-を画面から取り別の端末で開く)）。
3. 2 台の YouTube に、`MediaController` で再生・一時停止・シークを送り、再生位置を読む（[3 章](#3-動画コントローラー)）。
4. 時計を合わせ、2 台を同じ位置で止めてから、同じ時刻に再生を始める（[4 章](#4-2-台の同期再生)）。

Disney+ では、2 と 4 の一部が YouTube と違います（[Disney+ の場合](#disney-の場合)）。

図の部品と、ソースコードのファイルの対応です。

| 部品 | ファイル |
|---|---|
| `HookService`（タップの横取り、URL の取得） | [HookService.kt](https://github.com/aRaikoFunakami/overlay-video-controller/blob/main/app/src/main/java/dev/overlaycontroller/HookService.kt)、番組カードの見分け方は [Cards.kt](https://github.com/aRaikoFunakami/overlay-video-controller/blob/main/app/src/main/java/dev/overlaycontroller/Cards.kt) |
| 選択画面 | [Overlay.kt](https://github.com/aRaikoFunakami/overlay-video-controller/blob/main/app/src/main/java/dev/overlaycontroller/Overlay.kt) |
| 操作バー | [ControlPanel.kt](https://github.com/aRaikoFunakami/overlay-video-controller/blob/main/app/src/main/java/dev/overlaycontroller/ControlPanel.kt) |
| `MediaAccess`、`MediaController` での操作、同期の開始 | [Media.kt](https://github.com/aRaikoFunakami/overlay-video-controller/blob/main/app/src/main/java/dev/overlaycontroller/Media.kt) |
| 時計合わせ | [Clock.kt](https://github.com/aRaikoFunakami/overlay-video-controller/blob/main/app/src/main/java/dev/overlaycontroller/Clock.kt) |
| `ReceiverService`（受信と、受け付ける URL の確認） | [ReceiverService.kt](https://github.com/aRaikoFunakami/overlay-video-controller/blob/main/app/src/main/java/dev/overlaycontroller/ReceiverService.kt)、[Link.kt](https://github.com/aRaikoFunakami/overlay-video-controller/blob/main/app/src/main/java/dev/overlaycontroller/Link.kt) |
| `PressService`（Disney+ のボタンを押す） | [Press.kt](https://github.com/aRaikoFunakami/overlay-video-controller/blob/main/app/src/main/java/dev/overlaycontroller/Press.kt) |

## 1. 番組カードのタップを横取りする

YouTube では、一覧の番組カードを押すと、すぐにその端末で再生が始まります。その前に選択画面を出すには、カードへのタップを YouTube より先に受け取る必要があります。ここでは、アプリに届く前にタップを受け取り、必要なときだけアプリへ渡すことを「横取り」と呼びます。

Android 13（API 33）で、`AccessibilityService` に `TouchInteractionController` が加わりました。ユーザー補助のサービスがタッチ探索モード（TalkBack が使うモードで、指で触れた UI 要素を読み上げ、ダブルタップで押す）を要求すると、指の動きは動画アプリに届く前に `MotionEvent` としてサービスに来ます。`requestDelegating()` を呼ぶと、その指の操作は下のアプリへそのまま渡ります。

指が触れた瞬間（`ACTION_DOWN`）に、指の下が番組カードかを UI ツリーで調べます。カードでなければすぐに下のアプリへ渡すので、スクロールやボタンはふだんどおり動きます。カードなら保持しておき、指が離れたら（`ACTION_UP`）動画アプリの代わりに選択画面を出します。

抜粋元: [HookService.kt](https://github.com/aRaikoFunakami/overlay-video-controller/blob/main/app/src/main/java/dev/overlaycontroller/HookService.kt)

```kotlin
// HookService.kt（抜粋、ログ出力を省いた）
private fun setHooking(on: Boolean) {
    if (on == hooking) return
    hooking = on
    serviceInfo = serviceInfo.apply {
        flags = if (on) flags or AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE
        else flags and AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE.inv()
    }
    // タッチ探索を要求したあとに登録しないと効かない
    if (on) controller.registerCallback(mainExecutor, callback) else { controller.unregisterAllCallbacks(); if (!picking) close() }
}

private fun onTouch(e: MotionEvent) {
    when (e.actionMasked) {
        MotionEvent.ACTION_DOWN -> {
            downX = e.rawX; downY = e.rawY
            if (overlay != null) return delegate("自分の画面")
            val hit = cardAt(downX.toInt(), downY.toInt())
            if (hit == null) { delegate("カード以外"); return }
            held = hit
            takeShot() // 選択画面の背景に使う
            main.postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
        }
        MotionEvent.ACTION_MOVE ->
            if (held != null && hypot(e.rawX - downX, e.rawY - downY) > slop) delegate("指が動いた")
        MotionEvent.ACTION_POINTER_DOWN -> if (held != null) delegate("2本指")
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

`cardAt` は指の位置にある番組カードを UI ツリーから探す関数、`overlay` は表示中の選択画面、`slop` は指が動いたとみなす距離（`ViewConfiguration.scaledTouchSlop`）です。`longPress` は長押しの時間がたったら `delegate` を呼ぶ処理で、長押しは動画アプリのメニューにそのまま渡します。

コールバックを `onServiceConnected` で登録したときは、標準のタッチ探索が動いたままになり、すべてのタッチが吸い込まれました。タッチ探索を要求したあとに登録すると、このコールバックに来るようになりました。

横取りは、対象の動画アプリが前面にあるときだけ有効にしています。キーボードが出ている間も止めます。タッチ探索中はキーボードが TalkBack と同じ入力方式になり、ふつうのタップでは文字を打てなかったためです。

adb の `input tap` で送ったタップは、この横取りを通りませんでした。動作の確認は指で行う必要があります。

## 2. 動画の URL を画面から取り、別の端末で開く

選択画面で別の端末が選ばれたら、その端末で同じ動画を開きます。そのための URL を、送信側の画面から取ります。

番組カードの UI ツリーには、題名や長さはありますが、動画 ID や URL はありません。一方、カードのメニューから「共有」を選ぶと、Android の共有画面のプレビューに URL が表示されます。そこで、選択画面を不透明にして裏を隠し、その裏でユーザー補助からメニュー、共有の順に UI 要素を押し、プレビューの文字を読んでから共有画面を閉じます。

```mermaid
sequenceDiagram
  participant F as 指
  participant H as HookService
  participant O as 選択画面
  participant A as YouTube
  participant C as 共有画面
  F->>H: カードを押して離す
  H->>O: 表示（裏を隠す）
  H->>A: カードのメニューを ACTION_CLICK
  H->>A: 「共有」を ACTION_CLICK
  A->>C: 共有画面を開く
  H->>C: content_preview_text を読む
  H->>C: GLOBAL_ACTION_BACK で閉じる
  F->>O: 送り先を選ぶ
  O->>O: 読み取った URL を送る
```

抜粋元: [HookService.kt](https://github.com/aRaikoFunakami/overlay-video-controller/blob/main/app/src/main/java/dev/overlaycontroller/HookService.kt)

```kotlin
// HookService.kt（抜粋）
val text = windows.firstNotNullOfOrNull { w ->
    w.root?.findAccessibilityNodeInfosByViewId("com.android.intentresolver:id/content_preview_text")?.firstOrNull()?.text
}?.toString()
```

Pixel Tablet で各 10 回試し、すべて取れました。押してから URL が取れるまでの時間は、YouTube で 849〜1056ms、TVer で 986〜1758ms でした。大半は、メニューや共有画面が開くアニメーションを待つ時間です。この時間は縮められなかったので、選択画面を出した時点で取り始め、人が送り先を選ぶ時間と重ねています。

番組を開いて再生画面の共有ボタンから取る方法は使いませんでした。送信側で再生が始まってしまうためです。

受信側は、受け取った URL を `ACTION_VIEW` の `Intent` で開きます。YouTube は、直前と同じ URL の `Intent` を無視して開き直しませんでした。そのため、毎回違う値のクエリパラメータを付けています。

抜粋元: [ReceiverService.kt](https://github.com/aRaikoFunakami/overlay-video-controller/blob/main/app/src/main/java/dev/overlaycontroller/ReceiverService.kt)

```kotlin
// ReceiverService.kt
fun videoIntent(link: String): Intent {
    val yt = Uri.parse(link).host?.contains("youtube") == true
    val uri = Uri.parse(link).let { u -> if (yt) u.buildUpon().appendQueryParameter("oc", "${System.currentTimeMillis()}").build() else u }
    return Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).apply { if (yt) putExtra("force_fullscreen", true) }
}
```

## 3. 動画コントローラー

2 台で動画が開いたあとは、それぞれの YouTube に再生・一時停止・シークを送り、再生位置を読みます。これが 4 章の同期再生の土台になります。

通知へのアクセスを許可されたアプリは、`MediaSessionManager.getActiveSessions` に自分の `NotificationListenerService` を渡すと、他のアプリのメディアセッションの一覧を受け取れます。そこから得た `MediaController` で、再生・一時停止・`seekTo` を送り、再生状態と位置を読みます。

抜粋元: [Media.kt](https://github.com/aRaikoFunakami/overlay-video-controller/blob/main/app/src/main/java/dev/overlaycontroller/Media.kt)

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

`MediaAccess` はこのアプリの `NotificationListenerService` で、`getActiveSessions` に渡す許可の証明に使います。`pickPlayer` は、受け取った一覧から対応する動画アプリ（YouTube、Disney+ など）のセッションを選ぶ関数です。

YouTube は、位置を状態が変わったとき（再生、一時停止、シーク）にしか報告しません。表示する位置は、報告された位置と報告の時刻（`lastPositionUpdateTime`）から計算します。

これを使って、動画アプリの上に半透明の操作バーを重ねました。下の GIF は、Pixel の操作バーで一時停止、再生、−10 秒、+60 秒の順に押したところです。2 台で同期中なので、Galaxy も同じように動きます。

![操作バー](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/control-bar.gif)

再生速度は変えられません。YouTube のセッションに `setPlaybackSpeed` を送っても速度は変わりませんでした。

## 4. 2 台の同期再生

3 章の操作を使い、2 台の再生を同じ位置から同じ時刻に始めます。目標は、2 台の画面のずれを 1/60 秒（約 17ms）以内にすることです。

### 時計を合わせて、決めた時刻に play() を呼ぶ

```mermaid
sequenceDiagram
  participant P as 送信側
  participant G as 受信側
  P->>G: ? （100 回）
  G-->>P: 受信側の System.nanoTime
  P->>G: OFFSET（時計の差）
  P->>G: PREP 位置
  Note over P,G: 両方で pause と seekTo
  Note over P,G: 読み込みを待つ（YouTube 1.5 秒、Disney+ 3 秒）
  P->>G: START 共通の時刻（1 秒後）
  Note over P,G: その時刻に両方で play()
```

時計合わせは NTP と同じ考え方です。相手の時計は往復の真ん中で読まれたとみなし、誤差は最大で往復時間の半分になります。100 回のうち往復が最も短かった回を使います。

抜粋元: [Clock.kt](https://github.com/aRaikoFunakami/overlay-video-controller/blob/main/app/src/main/java/dev/overlaycontroller/Clock.kt)

```kotlin
// Clock.kt（抜粋）
val samples = (1..n).map {
    val t0 = System.nanoTime()
    out.write("?\n".toByteArray())
    val peer = inp.readLine().toLong()
    val t2 = System.nanoTime()
    Thread.sleep(10) // Wi-Fi の遅れはまとまって来るので、1 秒ほどに散らす
    ClockSample(offsetNs = peer - (t0 + t2) / 2, rttNs = t2 - t0)
}.sortedBy { it.rttNs }
```

Wi-Fi の遅れはまとまって起きることがあるので、10ms おきに 100 回、約 1 秒に散らして測ります。回数は測って決めた値ではありません。同じ Wi-Fi の Pixel Tablet と Galaxy Tab S5e で 4 回試すと、最短の往復は 3.1〜4.1ms でした。時計の誤差は 2ms 以内です。

`PREP` のあと、読み込みを待つ間も、同じ接続で 20ms ごとに `?` を送り続けます。接続が 3 秒空いたあとに送った `START` が、Galaxy に届くまで 6 秒かかったことがあったためです（Wi-Fi の省電力が原因と推定しています）。開始時刻を 1 秒後にしているのも、`START` が届くまでの余裕です。1 秒も測って決めた値ではありません。

開始は、共通の時刻の 20ms 前まで眠り、あとは時刻になるまでループで待って `play()` を呼びます。`Thread.sleep` は指定した時間より遅れて戻ることがあるので、最後だけループで待ちます。20ms は余裕として決めた値です。

抜粋元: [Media.kt](https://github.com/aRaikoFunakami/overlay-video-controller/blob/main/app/src/main/java/dev/overlaycontroller/Media.kt)

```kotlin
// Media.kt（抜粋）
val target = sharedNs - SyncClock.offsetNs // この端末の System.nanoTime に直した開始時刻
val wait = target - System.nanoTime() - 20_000_000
if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
while (System.nanoTime() < target) { /* spin */ }
yt.transportControls.play()
```

`SyncClock.offsetNs` は、時計合わせで求めた送信側の時計との差です（送信側では 0）。

`play()` は、2 台とも予定の 0.2ms 以内に呼べました。それでも、最初の版では画面が 129〜175ms ずれました（Pixel が先）。`play()` を呼んでから実際に映像が動くまでの時間が、端末によって違うためと考えています。この時間そのものは測っていません。

### 画面のずれを測る

`MediaController` が報告する位置は、画面に出ている映像の位置と一致しません。そのため、画面そのものを録画してずれを測りました。

1. 2 台の画面に、時計合わせ済みの共通の時刻を重ねて表示する。
2. タイムコードが映っているテスト動画を 2 台で同期再生する。
3. scrcpy で 2 台の画面を録画する。
4. 録画の各コマから、動画のタイムコードと共通の時刻を OCR で読み、「動画の位置 − 共通の時刻」を 2 台で比べる。

60fps の動画を 60Hz の画面で再生しているので、1 コマ（約 17ms）単位でずれが出ます。スクリプトは [tools/scripts/frame_skew.py](https://github.com/aRaikoFunakami/overlay-video-controller/blob/main/tools/scripts/frame_skew.py) で、使い方はファイルの先頭のコメントにあります。テスト動画には、タイムコード入りの 60fps の YouTube 動画（[Xs4H1zfSYRQ](https://www.youtube.com/watch?v=Xs4H1zfSYRQ)）を使いました。共通の時刻の表示と計測用の同期開始は、adb から送るデバッグ用のブロードキャストで行います（`android.permission.DUMP` で保護しているので、adb の shell からしか送れません）。コマンドは [ReceiverService.kt](https://github.com/aRaikoFunakami/overlay-video-controller/blob/main/app/src/main/java/dev/overlaycontroller/ReceiverService.kt) の先頭のコメントにあります。

### 結果（YouTube）

条件: 送信側 Pixel Tablet（Android 17）、受信側 Galaxy Tab S5e（Android 9）、同じ Wi-Fi、タイムコード入りのテスト動画。値は Pixel − Galaxy で、正の値は Pixel が先です。

| 開始のしかた | 再生前に止まっていた時間 | 画面のずれ |
|---|---|---|
| 最初の版（読み込みの待ち 3 秒） | 約 4 秒 | +93〜+144ms（6 回） |
| 同期中にシークバーで合わせ直す | 約 2.5 秒 | −69〜+62ms（5 回） |
| 待ち 1.5 秒、再生中の動画から開始 | 約 2.5 秒 | −11〜+46ms（4 回） |
| 待ち 1.5 秒、動画を開いた直後に開始 | 約 2.5 秒 | +104〜+198ms（3 回） |

最初は「同期を始めた直後はずれるのに、同期中にシークしたあとはそろう」という違いが見えていました。開始とシークで違う条件を 1 つずつ変えて測りました。

| 疑ったこと | 変えた条件 | ずれ | 判断 |
|---|---|---|---|
| 動画を開いた直後だから | 再生中の動画から開始する | +103、+127ms | ずれが残ったので違う |
| 開始する位置 | 開始を 0:30、1:00、2:00、シーク先を 0:30、2:00、4:00 | 開始は位置によらず +93〜+144ms、シークは −69〜+62ms | 位置ではなく、開始かシークかで分かれたので違う |
| シークの距離 | 一時停止して、同じ場所で再生する（距離 0） | +86、+134ms | 距離 0 でもずれたので違う |
| 再生前に止まっていた時間 | 開始の待ちを 3 秒から 1.5 秒にする（止まる時間が約 4 秒から約 2.5 秒に） | +14、+46ms | シークと同じくらいに小さくなった |

最後の候補は、開始では約 4 秒、シークでは約 2.5 秒止まっていたという違いが残っていたことから選びました。Galaxy の音声出力は、音が止まって 3 秒たつと待機状態になります（`dumpsys` で `Standby delay ns=3000000000` を確認）。再生を始めるときは、まず音声出力を待機から戻します。YouTube は映像を音に合わせて出すので、待機から戻るのが遅い端末は映像も遅れる、と推定しています。待機から戻るのにかかる時間は測っていません。

この結果から、YouTube の読み込みの待ちを 3 秒から 1.5 秒に縮めました。再生中の動画から始めたときは、目標の約 17ms に近い値（+17ms、−11ms）になります。動画を開いた直後に始めると、今も 100〜200ms ずれます。開始の直前に一瞬だけ再生して音声出力を待機から戻しておく方法も試しましたが、ずれは小さくなりませんでした。原因は不明です。

同期中に片方で一時停止やシークをすると、メディアセッションの状態の変化と位置の飛びからそれを見分け、送信側が 2 台まとめて `PREP` と `START` をやり直します。

## Disney+ の場合

Disney+ では、受信側で動画を開く方法（2 章）と、ずれの測り方（4 章）が YouTube と違います。

![Disney+ の同期再生（カメラで撮影した動画から 6 秒を切り出し）](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/disney-sync.gif)

Disney+ のリンクを `Intent` で開くと、作品のページまでしか開きません。そこで、受信側のユーザー補助（`PressService`）が、送信側で押されたのと同じ話の行（「シーズン1、第5話」など）か再生ボタンを UI ツリーから探し、`ACTION_CLICK` で押します。作品ページの話の一覧は、画面に近づくまで UI ツリーに出てこないので、一覧をスクロールしながら探します。`PressService` はタップを横取りしないので、Android 9 の受信側でも動きます。

Disney+ の再生画面は、スクリーンショットや画面録画では黒く写ります。上の GIF はカメラで撮った映像です。ずれは、プレーヤーの時刻表示の秒が変わる瞬間を、ユーザー補助で読んで共通の時刻で記録して測りました。2 回の中央値は 149ms と 161ms（Pixel が先）でした。Disney+ のメディアセッションが報告する位置は、Galaxy では時刻表示と数百 ms 食い違うことがあり、ずれの確認には使えませんでした。

## 実際に確認してみる

確認した環境:

- 送信側: Android 13 以上（タップの横取りに API 33 が必要）。確かめた端末は Pixel Tablet（Android 17）。
- 受信側: Android 9 以上。確かめた端末は Galaxy Tab S5e（Android 9）。
- 2 台が同じ Wi-Fi につながっていること。
- 2 台に YouTube アプリ。Disney+ を使う場合は、2 台に Disney+ アプリと、ログイン済みの契約が必要です。

注意:

このアプリは、外部のアプリから動画アプリを操作できることを確かめるための試作です。不具合が多く残っています。分かっているものは次のとおりです。

- YouTube のショート動画は、同期再生と操作バーに対応していません。受信側で開くだけです。
- Disney+ では、番組を押しても選択画面が出ないことがあります。
- 広告と、次の動画の自動再生には対応していません。広告が入ったときの動きは確かめていません。
- 再生速度は変えられません。
- 動画アプリの UI が変わると、番組カードの見分けや URL の取得が動かなくなります。

許可する前に、それぞれの許可で何ができるようになるかを書いておきます。

- ユーザー補助を許可すると、このアプリは画面に出ている内容をすべて読み、ほかのアプリを操作できるようになります。許可のときの確認画面にも、そう表示されます。
- 「制限付き設定を許可」は、Play 以外から入れたこのアプリに、その許可を与えられるようにする操作です。
- 通知へのアクセスを許可すると、すべての通知を読めるようになります。このアプリはメディアセッションを取るためだけに使っていますが、許可としてはその範囲が与えられます。
- 受信中は、TCP の 47300 番で、同じ LAN の機器からの接続を受け付けます。相手の確認（ペアリングや認証）はありません。受け付ける URL は、YouTube などの決めたホストの https の URL だけです。

試し終わったら、アプリをアンインストールすると、これらの許可もすべて消えます。

2 台に同じ APK を入れます。[Releases](https://github.com/aRaikoFunakami/overlay-video-controller/releases/tag/v0.1) から `overlay-video-controller-0.1.apk` をダウンロードしてください。

### 送信側（Pixel Tablet、Android 17）

ダウンロードした APK を「ファイル」アプリで開きます。

![ダウンロードの一覧](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/setup-pixel-01-downloads.png)

このアプリからのインストールを許可するか聞かれるので、「今回のみ」を選びます。

![インストールの許可](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/setup-pixel-02-allow-files.png)

「インストール」を押します。

![インストール](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/setup-pixel-03-install.png)

アプリを開くと、通知の許可を聞かれるので「許可」を選びます。続いて、許可が必要な 3 項目が「未許可」と表示されます。

![アプリの画面（未許可）](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/setup-pixel-04-app-not-granted.png)

Play 以外から入れたアプリは、Android 13 以降、ユーザー補助などの設定が「制限付き設定」になります。Android 17 の Pixel では「他のアプリの上に重ねて表示」も制限されていて、スイッチを押すと拒否されました。

![アクセスを拒否されました](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/setup-pixel-05-overlay-denied.png)

設定 → アプリ → Overlay Controller のアプリ情報を開き、右上の ⋮ から「制限付き設定を許可」を選びます。画面ロックの PIN を求められるので入力します（この画面はスクリーンショットでは黒く写るため載せていません）。

![制限付き設定を許可](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/setup-pixel-06-allow-restricted.png)

アプリの画面に戻り、「他のアプリの上に表示」を押して、スイッチをオンにします。

![他のアプリの上に重ねて表示](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/setup-pixel-07-overlay-on.png)

「通知へのアクセス」を押し、Overlay Controller を許可します。

![通知へのアクセス](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/setup-pixel-08-notification-access.png)

「ユーザー補助」を押し、「ダウンロードしたアプリ」の「Overlay Controller 番組選択」を開きます。

![ユーザー補助の一覧](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/setup-pixel-09-accessibility-list.png)

スイッチをオンにすると、デバイスのフル コントロールを許可するか聞かれるので「許可」を選びます。

![フル コントロールの許可](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/setup-pixel-10-full-control.png)

3 項目が「許可済み」になったら完了です。送信側でも受信する場合は、「停止中」を押して「受信中」にします。

![許可済み](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/setup-pixel-11-receiving.png)

### 受信側（Galaxy Tab S5e、Android 9）

「マイファイル」の「内部ストレージ」→「Download」で APK を開き、「パッケージインストーラ」で開きます。Play プロテクトがスキャンを勧めるので、「アプリをスキャン」を押します。

![Play プロテクト](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/setup-galaxy-01-play-protect-scan.png)

「このアプリは安全です」と出たら「インストール」を押します。

![このアプリは安全です](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/setup-galaxy-02-play-protect-safe.png)

アプリを開き、「他のアプリの上に表示」を押して、「フローティング表示」の「権限を許可」をオンにします。

![フローティング表示](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/setup-galaxy-03-floating.png)

「通知へのアクセス」を押し、「Overlay Controller 同期再生」を許可します。

![通知へのアクセス](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/setup-galaxy-04-notification-access.png)

Disney+ を使う場合は、設定の「ユーザー補助」→「インストール済みのサービス」→「Overlay Controller 同期再生の操作」をオンにします。YouTube だけなら不要です。

![同期再生の操作](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/setup-galaxy-05-press-service.png)

アプリの画面で「停止中」を押して「受信中」にします。

![受信中](https://raw.githubusercontent.com/aRaikoFunakami/overlay-video-controller/main/docs/images/setup-galaxy-06-receiving.png)

### 動かす

送信側の YouTube で「Sintel Open Movie」を検索し、一覧の「Sintel - Open Movie by Blender Foundation」（[eRsGyueVLvQ](https://www.youtube.com/watch?v=eRsGyueVLvQ)）のカードを指で押します。選択画面で「この端末でも同時に再生」がオンになっていることを確かめ、受信側の端末を選びます。2 台で再生が始まり、送信側に操作バーが出ます。

うまくいかないときは、次を確かめてください。アプリの画面の「ログ」にも、何が起きたかが出ます。

- 選択画面が出ず、そのまま再生が始まる: 送信側のユーザー補助「Overlay Controller 番組選択」がオンか。YouTube の一覧（ホームや検索結果）のカードを押しているか。キーボードが出ている間は横取りしません。
- 選択画面に受信側の端末が出ない: 2 台が同じ Wi-Fi にあるか。受信側が「受信中」か。それでも出ないときは、送信側のアプリの「手動の送信先」に、受信側のアプリの画面の上部に出ている IP アドレスを入れます。
- 受信側で動画は開くが、同期再生が始まらない: 2 台とも「通知へのアクセス」が許可済みか。
- Disney+ で、受信側が作品ページから先に進まない: 受信側のユーザー補助（Android 9 では「Overlay Controller 同期再生の操作」）がオンか。

自分でビルドする場合は、Android Studio に同梱の JDK を使って次を実行します。

```
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
./gradlew :app:assembleDebug
```

## この方式の限界

### そもそも外から操作できないアプリ

TVer と Prime Video でも同じ方法を試しましたが、再生位置を読むこともシークもできませんでした。

| アプリ | リンクで開く | 一時停止・再生 | 位置を読む | シーク |
|---|---|---|---|---|
| TVer | できる | 画面のボタンを押す | できない | できない |
| Prime Video | できる | できる | できない | できない |

TVer はメディアセッションを作りません。シークバーは役割も値も持たない独自の UI 要素で、ユーザー補助からも動かせませんでした。Prime Video はメディアセッションを作りますが、報告する位置は再生位置と関係なく 0〜3 秒ほどを行き来する値で、長さは報告しません。`seekTo` を送っても無視しました。公開 API の範囲でほかの経路も探しましたが、見つかりませんでした。同期再生は、位置を読めてシークできることが前提なので、この 2 つでは作れません。

### UI はアプリごとに解析し、変われば作り直し

URL の取り方も、ボタンの押し方も、それぞれのアプリの画面の作りに合わせて書いています。いま依存しているものの例です。

- 共有画面のプレビューのリソース ID `com.android.intentresolver:id/content_preview_text`
- YouTube のカードのメニューボタンの説明文「その他の操作」、メニューの「共有」、ミニプレーヤーの閉じるボタン `com.google.android.youtube:id/modern_miniplayer_close`
- TVer の長押しメニューの「シェア」と、その先の「さらに表示」
- Disney+ の共有ボタン `com.disney.disneyplus:id/detailShareButton`、話の一覧 `detailRecyclerView`、話の行の説明文「シーズン1、第5話、…」、再生ボタンの文字

文字で探している部分は、端末の言語が日本語のときにしか合いません。アプリの更新でリソース ID や文言、画面の順番が変わると、そのアプリについて UI ツリーを調べ直し、該当する部分を書き直すことになります。

### 同期のずれもアプリごとに対策が要る

YouTube で効いた対策（止まっている時間を 3 秒未満にする）は、Disney+ では効きませんでした。Disney+ は読み込みの待ちを 1.5 秒にするとずれが大きくなったので、3 秒のままにしています。Disney+ では新しい位置の読み込みにかかる時間が効いていて、Pixel 側でシークして合わせ直すと +332ms ずれました。

再生中のずれを自動で詰める補正も作りましたが、外しました。5 秒ごとに 2 台の位置を比べ、先に進んでいる端末をずれの分だけ一時停止する方式です。1 回目はずれが 156ms から 72ms に縮みました。続けると、止める長さが 152ms、173ms、386ms と大きくなっていきました。YouTube は一時停止して再開すると、報告する位置が 170〜390ms 狂います。補正に使う値が補正の操作で狂うので、補正が発散しました。いまは、補正が必要と判断した回数をログに記録するだけにしています。

ずれの原因は、音声出力の待機のような端末側の事情と、読み込みや位置の報告のしかたのような動画アプリ側の事情が重なっています。後者はアプリごとに違い、アプリの中は見えないので、1 つずつ測って調べるしかありません。動画を開いた直後に YouTube で同期を始めたときの 100〜200ms のずれは、原因がまだ分かっていません。
