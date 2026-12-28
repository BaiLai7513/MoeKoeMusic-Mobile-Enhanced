# Phase 1：全屏播放页 Compose 正式迁移 — 架构与接口契约

> 状态：进行中（2026-12-15）。本文件是子智能体团队协作的唯一接口契约。
> 所有实现以本文件为准；若接口需要变更，先由 lead 更新本文件。

## 0. 目标与范围

把当前 React 全屏播放页（`src/app/player.tsx`，811 行）迁移为原生 Compose 全屏页，**允许微调**（布局更顺手），
并把这些「复杂动作」**原生化**：喜欢 / 分享 / 加到歌单 / 音质选择。

Phase 1 交付（本次）：
- Compose 全屏页：顶栏、封面⇄歌词翻页（旋转唱片）、标题/歌手、进度条+倍速/定时药丸、操作行（喜欢/歌单/分享）、
  传输行（模式/上一首/播放暂停/下一首/队列）、队列面板（查看+点选跳转）、操作面板、倍速面板、定时面板、Toast、错误/缓冲态。
- 原生歌词仓库（LRC 解析 + 拉取 + 磁盘缓存 + 当前行）。
- 原生动作层（喜欢、歌单列表、加到歌单、分享、音质/倍速偏好）。
- 入口：稳定默认走原生页（旧 React `/player` 仍保留作回退，直到验收）。
- JS 桥：原生事件 → JS store 同步；JS 设置 → 原生偏好同步。

Phase 1 明确**不做**（留到下一阶段）：
- 队列删除/重排（JS store 的 queue 镜像会失同步，风险高）；Phase 1 队列面板只读 + 点选跳转。
- 歌词逐字（KRC）动画；只做 LRC 行级高亮 + 自动滚 + 点行 seek。
- 完整下载面板（保留「下载」入口跳回旧页面或后续补）。

## 1. 约束（所有成员必须遵守）

- 仓库根：`D:\Desktop\MAKE\MoeKoeMusic-Mobile`。只改 `native/android/**`、`src/**`、`scripts/**`；**不要手改 `android/` 生成目录**
  （lead 在集成时把 `native/android/player/*.kt`、`native/android/compose/*.kt` 同步过去）。
- **不要运行 gradle / 不要打 APK / 不要 adb install**（多个成员并发会互相锁 build；由 lead 统一构建）。
  可以跑 `node --test scripts/...`（JS 回归）。
- **不新增第三方依赖**（构建是 `--offline`，本地缓存没有新库）。封面图自行用 `HttpURLConnection + BitmapFactory` 加载。
- 保持包名 `com.moekoe.music`、签名、用户数据；不碰 VIP/SVIP 领取逻辑（仍在 JS）。
- 不记录凭据（token/userid/dfid 等）、不记录歌词正文/直链 URL。
- Kotlin 目标：`-Xjvm-default` 无特殊；Kotlin 2.1.20，Android minSdk 见 build.gradle；可用：coroutines-android、media3、Compose material3 1.5.0-alpha17。
- 现有 JS 回归（25 个测试）必须保持通过：`node --test scripts/player-transport.test.cjs scripts/native-resolver-session.test.cjs scripts/player-shuffle-reorder.test.cjs`
- 旧 React 播放页（`src/app/player.tsx`）保持可用作回退；原生页不可用/被禁时行为不变。

## 2. 文件归属（write scopes，互不重叠）

| 成员 | 独占写范围 |
|---|---|
| `compose-ui` | `native/android/compose/**`（`PlayerPreviewActivity.kt` 可重写；可新增同目录 `.kt`） |
| `lyrics-native` | `native/android/player/NativeLyrics.kt`、`scripts/native-lyrics-tests/**` |
| `actions-native` | `native/android/player/NativeLibrary.kt`、`NativePlayerPrefs.kt`、`NativeLibraryModule.kt`、`PlayerPackage.kt`、`scripts/native-library-tests/**` |
| `bridge-entry` | `native/android/player/PlayerModule.kt`、`SystemModule.kt`、`src/features/system/player-preview.ts`、`src/features/system/native-player-bridge.ts`、`src/components/ui/mini-player.tsx`、`src/features/settings/store.ts`、`src/lib/share.ts`、`src/app/_layout.tsx` |
| `lead` | 其余（含 `src/features/player/**`、`plugins/**`、构建/安装/集成），以及本文件 |

## 3. 接口契约

### 3.1 `com.moekoe.music.player.NativeLyrics`（文件 `native/android/player/NativeLyrics.kt`）

```kotlin
package com.moekoe.music.player

object NativeLyrics {
    data class Line(val timeMs: Long, val text: String)

    /** 纯函数：解析 LRC（与 JS song-url 同口径的 parseLrc，逐行多时间戳、排序、去重）。 */
    fun parseLrc(content: String): List<Line>

    /** 纯函数：给定位置返回当前行下标；无命中返回 -1（二分查找）。 */
    fun activeIndex(lines: List<Line>, positionMs: Long): Int

    /** 阻塞网络+缓存；调用方在 Dispatchers.IO 调用。失败返回缓存或空列表，不抛异常。 */
    @Synchronized
    fun load(context: android.content.Context, hash: String, albumAudioId: String? = null): List<Line>
}
```

- `load` 顺序：内存缓存 → 磁盘缓存（`context.filesDir/lyrics/<hash>.json`）→
  `NativeSongResolver.fetchLyrics(hash, albumAudioId, PlayerModule.resolverSession)`（已存在，返回原始 LRC 文本）→
  `parseLrc` → 写磁盘 → 返回。网络失败/无候选 → 回退磁盘缓存；都没有返回空列表。
- `hash` 为空直接返回空列表。
- 不要打印歌词正文。
- 约束：`PlayerModule.resolverSession` 是队友 `bridge-entry` 所在文件中的 `internal` 成员（同模块可访问），直接使用即可，不要改 `PlayerModule.kt`。

### 3.2 `com.moekoe.music.player.NativePlayerPrefs`（文件 `native/android/player/NativePlayerPrefs.kt`）

```kotlin
package com.moekoe.music.player

object NativePlayerPrefs {
    fun quality(context: android.content.Context): String   // 默认 "320"
    fun setQuality(context: android.content.Context, quality: String)
    fun rate(context: android.content.Context): Float        // 默认 1f
    fun setRate(context: android.content.Context, rate: Float)
}
```

- SharedPreferences 名 `moekoe_native_player_prefs`（普通偏好，不含敏感数据）。
- quality 合法值：`128/320/flac/high/viper_atmos/viper_clear/viper_tape`（非法回退 `320`）；
  rate 合法值：`0.5/0.75/1/1.25/1.5/2`（非法回退 `1f`）。

### 3.3 `com.moekoe.music.player.NativeLibrary`（文件 `native/android/player/NativeLibrary.kt`）

```kotlin
package com.moekoe.music.player

object NativeLibrary {
    data class Playlist(val listid: String, val gid: String, val name: String, val count: Int, val isLike: Boolean)
    data class Track(val hash: String, val title: String, val artist: String,
                     val albumId: String? = null, val albumAudioId: String? = null)
    data class Snapshot(val playlists: List<Playlist>, val liked: Map<String, String>)

    @Synchronized fun load(context: android.content.Context, force: Boolean = false): Snapshot
    @Synchronized fun toggleLike(context: android.content.Context, track: Track): Boolean // 返回新的 liked 状态
    @Synchronized fun addToPlaylist(context: android.content.Context, listid: String, track: Track): Boolean
    fun share(context: android.content.Context, track: Track)
    fun invalidate()
}
```

- 端点与参数严格对照 JS：`api/module/user_playlist.js`、`playlist_tracks_add.js`、`playlist_tracks_del.js`、
  `playlist_track_all.js`（以及 `api/util/request.js` / `helper.js` 的签名与默认参数）。
- 登录态：`PlayerModule.resolverSession`（`token/userid/KUGOU_API_MID/mid/dfid`）。未登录（无 token/userid）时：
  `load` 返回空快照，`toggleLike`/`addToPlaylist` 抛 `IllegalStateException("请先登录")`（Compose 侧捕获转 Toast）。
- 歌单列表：`user_playlist({page:1, pagesize:200})` → `data.info[]`；跳过 `authors` 非空的（收藏专辑）；
  `isLike = name == "我喜欢"`；`listid`、`gid` 取 `list_create_gid`。字段解析参考 `src/features/library/library-api.ts`。
- liked 映射：取 like 歌单的 `playlist_track_all`（gid，page 1..4，pagesize 300）→ `hash -> fileid`。
- `toggleLike`：语义严格对齐 `src/features/library/store.ts` 的 `toggleLike`：
  - 已喜欢：用 fileid 调 `playlist_tracks_del`（listid = like 歌单 listid）；fileid 为空时先刷新映射。
  - 未喜欢：`playlist_tracks_add`，data 串 `"<artist> - <title>|<hash>|<albumId>|<albumAudioId>"` 中 `,|` 替换为空格（见 library-api.ts）。
  - 成功后更新内存 liked 映射并 emit 事件 `MoeKoeLibrary:changed`（payload 可为空 map）。
- `addToPlaylist`：`playlist_tracks_add({listid, data})`；成功后 emit `MoeKoeLibrary:changed`。
- `share`：`Intent.ACTION_SEND` + `text/plain` + `Intent.createChooser(..., "分享歌曲")`；
  文案与 JS `src/lib/share.ts` 一致：
  `分享歌曲《<artist> - <title>》,快来听听吧! https://music.moekoe.cn/share/?hash=<hash>`。
- 签名：本文件内自行实现小工具（可参考 `NativeSongResolver.kt` 的 `sign`/`md5` 与 `api/util/request.js`），
  概念版（lite）参数：appid=3116、clientver=11440、盐 `LnT6xpN3khm36zse0QzvmgTZ3waWdRSA`。
  **不要改 `NativeSongResolver.kt`**（lead 所有）。
- 事件出口：`PlayerModule.sleepObserver.get()?.emitNativeEvent("MoeKoeLibrary:changed", null)`（bridge-entry 会在 PlayerModule 加 `emitNativeEvent`）。

### 3.4 `com.moekoe.music.player.NativeLibraryModule`（文件 `native/android/player/NativeLibraryModule.kt`，并在 `PlayerPackage.kt` 注册）

RN 模块名 `MoeKoeLibrary`，供 JS 桥调用：

```kotlin
class NativeLibraryModule(reactContext: ReactApplicationContext) : ReactContextBaseJavaModule(reactContext) {
    override fun getName() = "MoeKoeLibrary"
    @ReactMethod fun openShare(hash: String, title: String, artist: String, promise: Promise)
    @ReactMethod fun syncPreferences(quality: String, rate: Double, promise: Promise) // 写 NativePlayerPrefs；回 true
    @ReactMethod fun getPreferences(promise: Promise) // { quality: String, rate: Double }
}
```

- `openShare`：调 `NativeLibrary.share`，回 `true`。
- `PlayerPackage.kt`：把 `NativeLibraryModule` 加入 `createNativeModules` 列表（保留现有模块）。

### 3.5 `PlayerModule.kt` 新增（`bridge-entry` 负责，仅供同模块原生调用）

```kotlin
internal fun currentLogicalMode(): String = logicalMode
internal fun emitNativeEvent(name: String, payload: Any?) = emit(name, payload)
internal fun sendUiCommand(command: String, extras: Map<String, Any?> = emptyMap()) // emit "MoeKoePlayer:uiCommand"
internal fun currentSleepTimerState(): NativeSleepTimer.State? // 最近一次 publishSleepTimerState 的快照
internal fun currentSleepTimerSnapshotAgeMs(): Long             // 距快照的 elapsedRealtime 毫秒差
```

- `sendUiCommand` payload map：`command` + extras（String/Boolean/Int/Double 直接放）。
- `publishSleepTimerState` 内同时保存快照 + `SystemClock.elapsedRealtime()`。

### 3.6 `SystemModule.kt` 新增（`bridge-entry` 负责）

```kotlin
@ReactMethod fun openPlayerPage(dark: Boolean, accent: String?, promise: Promise)
```

- 以 `Intent` 启动 `com.moekoe.music.compose.PlayerPreviewActivity`，带 extras：`"dark"`(Boolean)、`"accent"`(String?，`#RRGGBB`)。
- 保持 `exported=false` 与现有「同应用内部」限制；Activity 不存在时 resolve `false`。
- 保留旧的 `openPlayerPreview()` 不动。

### 3.7 事件（原生 → JS）

| 事件 | payload | JS 处理（`native-player-bridge.ts`） |
|---|---|---|
| `MoeKoePlayer:uiCommand` | `{command, ...}` | `cycleMode` → `playerActions.cycleMode()`；`rate` → `playerActions.setRate(rate)`；`sleepTimer` → `sleepTimerActions.start(minutes)` / `startTrack()` / `cancel()`；`quality` → `settingsActions.setQuality(quality)` |
| `MoeKoeLibrary:changed` | 任意 | 去抖刷新 `libraryActions.refresh()` |
| `MoeKoePlayer:sleepTimer` | 现有 | 现有 `sleep-timer.ts` 已处理，不动 |

### 3.8 Compose 页面契约（`compose-ui`；`PlayerPreviewActivity.kt`）

- 保持类名 `com.moekoe.music.compose.PlayerPreviewActivity`（manifest/插件不改名）。
- 读 Intent extras：`"dark"`（缺省用 `isSystemInDarkTheme()`）、`"accent"`（`#RRGGBB`，缺省用内置强调色）。
- 通过 `PlayerModule.sleepObserver.get()` 取 `currentLogicalMode()` / `currentSleepTimerState()` / `currentSleepTimerSnapshotAgeMs()` / `sendUiCommand(...)`。
- 通过 `NativeLyrics.load(...)`（IO 线程）拿歌词；`NativeLibrary.load/toggleLike/addToPlaylist/share`；`NativePlayerPrefs.quality/rate`。
- 播放控制：`controller.play()/pause()`、`seekToNext()/seekToPrevious()`、`seekTo(ms)`、`setPlaybackSpeed(rate)`。
- 模式：显示以 `currentLogicalMode()` 为准（sequence/shuffle/single）；点击循环 → `sendUiCommand("cycleMode")`（由 JS 执行固定随机重排，保持 JS 队列镜像一致）。**不要**直接改 `shuffleModeEnabled`。
- 倍速：初始 `controller.playbackParameters.speed`（或 `NativePlayerPrefs.rate`）；切换 → `controller.setPlaybackSpeed(r)` + `NativePlayerPrefs.setRate` + `sendUiCommand("rate", mapOf("rate" to r.toDouble()))`。
- 音质：初始 `NativePlayerPrefs.quality(applicationContext)`；切换 → 存偏好 + `sendUiCommand("quality", mapOf("quality" to q))` + 重新解析当前曲：
  `NativeSongResolver.resolve(hash, null, q, PlayerModule.resolverSession)`（IO，返回 `NativeSongResolver.ResolveOutcome`，取 `.resolved`；`.resolved == null` 或网络失败时回滚旧 URL 并 Toast）
  → 用 `controller.replaceMediaItem(currentIndex, newItem)`（保留 mediaId/元数据/customCacheKey；尽量保持位置与播放状态；失败恢复旧 URL 并 Toast）。
  注意 `NativeSongResolver.resolve` 是 `@Synchronized` 阻塞调用，必须在 `Dispatchers.IO` 执行。
- 睡眠定时：chip 显示来自快照（`remainingMs - snapshotAge`，本地每秒递减）；面板选项 `15/30/60/90 分钟`、`本曲结束`、`取消` → `sendUiCommand("sleepTimer", mapOf("action" to "duration"/"track"/"cancel", "minutes" to m))`。
- 队列面板：读 `controller.mediaItemCount/getMediaItemAt(i)`，只读展示标题 + 当前高亮，点选 `controller.seekTo(i, 0)`。
- 喜欢/歌单/分享：`NativeLibrary`。喜欢状态来自 `NativeLibrary.load` 的 `liked`；切换后 Toast（已加入/已移出「我喜欢」）。
- 封面：`controller.currentMediaItem?.mediaMetadata?.artworkUri`（`buildMediaItem` 已写入）→ `HttpURLConnection + BitmapFactory`（IO）→ 内存缓存；旋转唱片在暂停时停转；失败显示占位符 `♫`。
- 歌词页：LazyColumn 高亮当前行 + 自动滚动 + 点击行 seek；用户手动滚动后短暂停止自动跟随。
- 退出：`finish()`；`BackHandler` 或 `onBackPressed` 只关闭页面，不影响播放服务。
- 轮询：前台 250ms 刷新；`ON_STOP` 停（沿用现有生命周期处理）。

## 4. JS 入口（`bridge-entry`）

- `src/features/system/player-preview.ts`：新增
  `openPlayerPage(dark: boolean, accent: string | null): Promise<boolean>`（调 `NativeModules.MoeKoeSystem.openPlayerPage`）。
  保留 `isPlayerPreviewAvailable` / `openPlayerPreview`。
- `src/components/ui/mini-player.tsx`：`openPlayer()` 改为：若 `isPlayerPreviewAvailable()` 为真 →
  `openPlayerPage(useIsDark 当前值, palette.accent)`；失败/不可用 → 原 `router.push('/player')` 回退。保持 800ms 去抖。
- `src/features/system/native-player-bridge.ts`（新）：订阅第 3.7 节事件并分发；在 `src/app/_layout.tsx` 顶层 import 一次。
- `src/features/settings/store.ts`：hydrate 完成与 `setQuality`/`setPlaybackRate` 后调
  `NativeModules.MoeKoeLibrary.syncPreferences(quality, rate)`（`try/catch`、可选链，模块不存在时静默忽略）。
- `src/lib/share.ts`：优先 `NativeModules.MoeKoeLibrary.openShare(hash, title, artist)`，不可用时回退 RN `Share`。
- 订阅去重/去抖；不打印凭据。

## 5. 验收（Phase 1）

- [ ] `:app:assembleRelease` 通过（lead 执行）。
- [ ] JS 回归 25/25。
- [ ] 真机：迷你播放器点击 → 打开 Compose 全屏页（旧 React 页不再默认出现，路由回退仍可用）。
- [ ] 唱片旋转/暂停；封面真实加载；封面⇄歌词翻页；歌词逐行高亮/自动滚/点行 seek。
- [ ] 喜欢/取消喜欢、加到歌单、分享、音质切换、倍速、定时、模式（顺序/随机/单曲）、进度拖动、队列点选跳转。
- [ ] 前后台/锁屏/媒体卡片仍正常；关闭 Compose 页不影响播放。
