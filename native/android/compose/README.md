# 原生全屏播放页（Compose，Phase 1）

`com.moekoe.music.compose.PlayerPreviewActivity` 是旧 React 全屏播放页（`src/app/player.tsx`）的
原生 Compose 等价实现。它**只订阅既有 `MusicPlayerService` 的 MediaSession**：不创建第二播放器、
不自动播放、不重建队列；切歌/模式重排/偏好仍以 JS store 为权威（经 `PlayerModule.sendUiCommand`
回传），离开页面只 `finish()`，播放服务、媒体通知与锁屏控制不受影响。

契约见 [PHASE1-ARCHITECTURE.md](./PHASE1-ARCHITECTURE.md) §3.8。本文只记录实现结构、行为与已知边界。

## 文件结构

| 文件 | 职责 |
|---|---|
| `PlayerPreviewActivity.kt` | Activity 入口：读取 Intent extras（`"dark"` / `"accent"`）、edge-to-edge 窗口与状态栏图标反色、提供配色；保留旧的 `PlayerPreviewNavigation` |
| `PlayerDetailScreen.kt` | 全屏页主体：MediaController 连接/释放、生命周期与 250ms 轮询、状态派生、动作（喜欢/分享/模式/倍速/定时/音质重解析与回滚/队列）、布局 |
| `PlayerTheme.kt` | 由 `dark` + `accent(#RRGGBB)` 派生整套配色（对齐 `theme.ts` + `accents.ts` 的 accent 覆盖算法）；解析失败/缺省回退内置粉色 |
| `PlayerFormat.kt` | 音质/倍速/定时常量与展示格式化（`formatClock`、`formatLongClock`、`formatRate`、音质名），口径对齐 JS |
| `PlayerIcons.kt` | 自带的 24×24 矢量图标（`PathParser` + `ImageVector`）；不引入 material-icons 依赖 |
| `PlayerWidgets.kt` | 自绘组件：`Spinner`、`BufferingSlot`、`PlayerIconButton`、`PlayPauseButton`、`PillButton`、`PillActionButton`、`StatusPill`、`PlayerSeekBar` |
| `CoverArt.kt` | 封面下载（`HttpURLConnection + BitmapFactory`，IO 线程，内存 `LruCache`）+ 旋转唱片（暂停停转，失败/无图显示 `♫` 占位） |
| `LyricsPage.kt` | 歌词页：`LazyColumn` 行级高亮、居中自动滚动、用户拖动后 3.5s 内暂停跟随、点行 seek、加载/空态 |
| `PlayerPanels.kt` | 底部面板与内容：队列（只读+点选跳转）、添加到歌单、倍速、音质、睡眠定时 |

## 入口与主题

- 入口：`SystemModule.openPlayerPage(dark, accent)` 启动本 Activity，extras 为 `"dark"`（Boolean）与
  `"accent"`（`#RRGGBB`，可空）。`"dark"` 缺失时跟随系统 `isSystemInDarkTheme()`；`"accent"` 缺失、
  非 `#RRGGBB` 或解析失败时回退内置粉色（亮 `#FF5C9E` / 暗 `#FF7EB6`）。
- 旧 `SystemModule.openPlayerPreview()` 与 `PlayerPreviewNavigation.open(context, enabled)` 保持可用。
- edge-to-edge：`WindowCompat.setDecorFitsSystemWindows(window, false)` + 根布局 `safeDrawingPadding()`；
  状态栏/导航栏透明，图标明暗随主题切换；窗口底色预置为渐变顶部色，避免深色首帧闪白。
- 配色：亮/暗两套基础色与 `theme.ts` 对齐；强调色按 `accents.ts` 规则派生 `accentPressed`/`accentSoft`/
  `gradientStart`/`gradientEnd`/`playerTop`/`placeholderStart` 等。命中 6 个内置预设时，暗色渐变沿用该预设
  亮色基色（与旧页 `shared` 口径一致）；未知强调色按自身派生。

## 已实现交互

- **连接与生命周期**：`MediaController.Builder` 连接 `MusicPlayerService`；`ON_START/ON_RESUME` 才跑
  250ms 前台轮询，`ON_STOP/ON_PAUSE` 立即停；离开组合时移除 listener 并 `MediaController.releaseFuture`。
  连接失败显示重试/返回。
- **顶栏**：返回（`finish()`）、「正在播放」、封面/歌词页指示点（可点切换）、右侧音质药丸（当前音质，点开音质面板；
  重解析/替换期间显示「切换中」高亮）。
- **封面页**：真实封面来自 `currentMediaItem.mediaMetadata.artworkUri`，IO 下载 + 内存 LruCache（按字节、
  上限 8–48MB），失败/无封面显示渐变 + `♫`；唱片 24s/圈匀速旋转，暂停/后台停转并保持角度，恢复续转；
  曲名/歌手来自 `mediaMetadata.title/artist`，未知名兜底「未知歌曲/未知歌手」。
- **歌词页**：进入/翻页途中按当前 hash 在 IO 调 `NativeLyrics.load(applicationContext, hash, null)`；
  `NativeLyrics.activeIndex(lines, positionMs + 240)` 计算高亮（240ms 提前量对齐旧页）；`LazyColumn`
  自动把当前行移到视口约 44% 处；用户手动拖动后 3.5s 内不抢滚动，之后重新居中；点行 `controller.seekTo(timeMs)`；
  加载中/暂无歌词（纯音乐）态。
- **进度条**：自绘轨道+滑块，拖动仅预览（时间标签跟随、缓冲条隐藏），松手才 `seekTo`；缓冲条固定占 3dp
  高度，避免出现/消失时布局跳动；拖动中即使真实 `buffering` 也不显示缓冲条。
- **时间行**：当前时间（拖动时显示预览）/ 总时长；中间倍速药丸（非 1× 高亮）与睡眠定时药丸（生效高亮，
  剩余时间按 `currentSleepTimerState().remainingMs - currentSleepTimerSnapshotAgeMs()` 本地 500ms 递减，
  轮询校准；淡出中显示「淡出中」）。
- **操作行**：喜欢（心形；初始来自 `NativeLibrary.load` 的 `liked`；点击 IO 调 `NativeLibrary.toggleLike`，
  Toast「已加入/已移出『我喜欢』」，失败透传 `IllegalStateException`/`LibraryException` 文案并兜底）；
  添加到歌单（面板列出 `NativeLibrary.load` 歌单，点击 IO 调 `NativeLibrary.addToPlaylist`，成功 Toast+关闭；
  加到「我喜欢」后重读内存快照同步心形）；分享（`NativeLibrary.share`，Activity 上下文）。
- **传输行**：模式图标显示 `currentLogicalMode()`（sequence/shuffle/single，缺省回退 controller 标志）；
  点击 `sendUiCommand("cycleMode")`（不直接改 `shuffleModeEnabled`），650ms 防抖防连点；上一首/下一首/
  播放暂停（`playWhenReady` 决定 play/pause，忙态显示转圈）；队列按钮。
- **队列面板**：只读读取 `controller.mediaItemCount/getMediaItemAt(i)` 标题/歌手，当前项高亮；
  点选 `controller.seekTo(index, 0)` 并关闭；打开期间随当前项/队列长度变化刷新。
- **倍速面板**：0.5/0.75/1/1.25/1.5/2；初始显示 `controller.playbackParameters.speed`（未连上时
  `NativePlayerPrefs.rate`）；选择 → `controller.setPlaybackSpeed` + `NativePlayerPrefs.setRate` +
  `sendUiCommand("rate", mapOf("rate" to r.toDouble()))`；乐观显示，1.5s 未生效则回落真实值。
- **音质面板**：128/320/flac/high/viper_atmos/viper_clear/viper_tape（展示名对齐 JS）；初始
  `NativePlayerPrefs.quality`；选择 → `NativePlayerPrefs.setQuality` + `sendUiCommand("quality")` +
  IO 调 `NativeSongResolver.resolve(hash, null, target, PlayerModule.resolverSession)` →
  `controller.replaceMediaItem(index, newItem)`（显式保留 `mediaId` / `mediaMetadata` / `customCacheKey`，
  即 hash）；替换后 `prepare`（若 IDLE）→ `seekTo(index, oldPosition)` → 恢复 `playWhenReady`。
  解析失败/风控/暂不可用：保留旧 URL + Toast；替换抛错：保留旧 URL + Toast；替换后 12s 内当前曲报错：
  恢复旧 MediaItem + 旧位置 + 旧播放状态 + Toast（旧项非占位且替换前无错误时才回滚）。
- **睡眠定时面板**：15/30/60/90 分钟、本曲结束、取消（取消项常驻，无生效定时时禁用）；`sendUiCommand("sleepTimer", ...)`
  的 `duration`/`track`/`cancel`；激活项按快照高亮并显示剩余；取消/切换由原生 `NativeSleepTimer` 与 JS
  `sleepTimerActions` 既有链路生效。
- **空态/错误/等待**：无曲目显示「还没有正在播放的歌曲」+ 返回；`controller.playerError` 映射错误胶囊
  （2000..2999 → 网络/文件提示，其它 → 播放失败提示）；占位曲目等待首批直链时显示等待胶囊（播放中带转圈，
  暂停/终止时提示点击播放继续或按错误处理）。
- **返回键**：`BackHandler` 先关面板、再 `finish()`；不触碰播放服务。所有图标/药丸/页点/进度条均有
  `contentDescription`（或 Role.Button + 语义标签）；窄窗下传输行按可用宽度等比收缩（下限 0.55），
  操作行/时间行用权重与紧凑 padding，避免横向溢出。

## 音质切换的边界处理

- **当前曲是占位项（`moekoe-pending://`）时**：不直接 `replaceMediaItem`（会绕过 `PlayerModule` 的占位
  槽位簿记，存在 45s 等待超时/误判失败风险）。此时先落偏好 + 通知 JS，并把切换记为延后；等 controller
  当前项 URI 变为真实地址（占位解析完成）后再重新解析并替换；20s 内仍未就绪则放弃当前曲、Toast 说明
  「将在后续歌曲生效」。占位判定优先看 `currentMediaItem.localConfiguration.uri.scheme`（本进程内
  `InProcessBinder` 会保留完整 MediaItem）；若某天拿不到 LocalConfiguration，则退化为「正在缓冲且无时长」
  的保守判定，避免把未解析项当成真实项直接替换。
- **切歌/换队列竞争**：解析返回后校验 `controller === live && currentMediaItem.mediaId == hash &&
  currentMediaItemIndex == index`，不一致则不动当前曲，只提示「将在后续歌曲生效」。
- **已知限制（Phase 1）**：`replaceMediaItem` 不会更新 `PlayerModule.entries` 里保存的旧直链（仅当旧项仍
  是真实 URL 时）；JS 侧 `resolvedUris` 缓存也仍是旧音质 URL。若之后 JS 重新解析当前曲或 20 分钟后原生
  兜底刷新，可能回到旧音质 URL。当前曲若原为占位项，延后路径可避免该问题。彻底一致需要下一阶段让
  `PlayerModule` 提供“原生替换当前地址并更新 entry”的入口。

## 尚未迁移 / 留待后续

- 队列编辑（删除/清空/拖拽重排）：Phase 1 只读 + 点选跳转；编辑仍回旧 React 页。
- 歌词逐字（KRC）动画：只做 LRC 行级高亮 + 自动滚动 + 点行 seek。
- 睡眠定时自定义分钟（1–720）与面板内输入：只提供 15/30/60/90、本曲结束、取消。
- 下载入口、VIP/SVIP 领取：不触碰，仍在 JS/旧页。
- 喜欢/加歌单的 `NativeLibrary.Track` 目前 `albumId`/`albumAudioId` 为 null（Controller 侧
  `MediaItem` 元数据只带 title/artist/albumTitle/artworkUri，未携带这两个 ID）；若真机接口要求全部参数，
  需要 `PlayerModule` 把 `albumAudioId`/`albumId` 写进媒体元数据 extras 或暴露读取辅助。
- 占位项“解析失败”的终止文案（`PlayerModule.terminalText`）没有对外读取入口；Compose 侧只能通过
  `controller.playerError` 与占位/播放状态推断，解析超时类失败可能只显示等待/暂停态，不显示具体错误文案。

## 构建与验证状态

- 实现遵循 `PHASE1-ARCHITECTURE.md`，未新增任何第三方依赖；仅新增/修改本目录 `.kt` 与本文档。
- 本次实现**未运行 Gradle、未打 APK、未做真机验收**（按任务约束由 lead 统一构建）。本地用
  `kotlin-compiler-embeddable 2.1.20 + kotlin-compose-compiler-plugin-embeddable 2.1.20 + android-36 /
  Compose 1.9.3 / Media3 1.11.1 / RN 0.86 缓存依赖` 对 `native/android/compose/*.kt` 与所需
  `native/android/player/*.kt` 做了独立 `K2JVMCompiler` 编译校验（通过），并跑了配色/时间/倍速格式化的
  纯函数 JVM 冒烟测试。
- 真机验收项（见契约 §5）仍需构建后在设备上走查：真实封面加载/旋转、歌词自动滚动与手动拖动、音质切换与
  回滚、睡眠倒计时、前后台/锁屏/媒体卡片、窄窗/分屏布局。
