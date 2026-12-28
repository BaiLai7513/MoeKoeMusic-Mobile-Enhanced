# NativeLibrary / NativePlayerPrefs 纯逻辑回归

`Runner.kt` 覆盖 `native/android/player/NativeLibrary.kt` 与 `NativePlayerPrefs.kt` 中不依赖
Android Context / 网络 / `org.json` 运行时的纯逻辑（23 个测试）：

| 测试组 | 覆盖点 |
|---|---|
| 请求向量（6 个） | `user_playlist`、`playlist_tracks_add`（喜欢 / 普通两例）、`playlist_tracks_del`、`playlist_track_all`（page 1 / page 2）的**完整 URL**（方法、路径、query 顺序与编码）、**body 逐字节**（字段顺序、数字、JSON 转义）、**headers**（UA/Accept/x-router/dfid/clienttime/mid/kg-*，POST 的 Content-Type）、**lite 签名** |
| 签名 / 编码 | `md5Hex` 已知向量；`signAndroidRequest` 与真实 `api/util/helper.js` 的 `signatureAndroidParams`（lite）逐向量一致；参数顺序无关；body 参与签名；`encodeQueryValue` 对齐 axios 1.20 `buildURL` 的 encode（`+`、`,`、`:`、`$`） |
| data 串 / body | `buildAddTrackData` 的 `,`/`|` → 空格清洗与空 album 字段；`buildAddSongResourcesJson` 按 `,`/`|` 拆分、`Number(raw \|\| 0)` 的数字字面量（空/`0x`/`0b`/`0o`/指数/小数/NaN→`null`/`-0`→`0`/超 2^53 取整）；`buildDeleteSongsBody` 的 `fileid` 数字处理 |
| JSON 转义 | `jsonString` 对齐 `JSON.stringify`：引号、反斜杠、`\n`/`\t`/`\r`/`\b`/`\f`、控制字符 `\u00xx`、`/` 与中文不转义、DEL 不转义 |
| 响应辅助 | `shouldStopTrackRefPage`（`songs.length < 300 || (total > 0 && page * 300 >= total)`）；`pickText` / `pickStringLike` / `pickNumber`；`isJsTruthy`（`authors` 跳过口径：空数组/空对象为真，`null`/`0`/`NaN`/`""`/`false` 为假） |
| 乐观喜欢映射 | `mergeLikedSnapshot` 对 `pendingLikes` / `pendingUnlikes` 的合并：服务端已确认清 pending、未确认保留 `""`、刚取消的残留从结果移除且 pending 保留、同一 hash 同时在两集合时的 JS 处理顺序、不修改传入 map |
| 登录态 / 偏好 | `LibraryAuth.loggedIn` 同 JS `isLoggedIn`；`NativePlayerPrefs.normalizeQuality`（合法 7 档，其余回退 `320`）与 `normalizeRate`（合法 6 档，NaN/Inf/越界回退 `1f`） |

## 期望值来源（不是手写猜的）

请求向量由同目录 `verify-vectors.cjs` 生成：它 `require` 真实的 `api/module/user_playlist.js`、
`playlist_tracks_add.js`、`playlist_tracks_del.js`、`playlist_track_all.js` 与真实
`api/util/helper.js`（`process.env.platform='lite'`），用假会话（`test-token-abc` / `10001` /
`test-mid-xyz` / `test-dfid`）和固定时钟 `1700000000`，按 `api/util/request.js` 的
默认参数 / 头部 / `Object.assign` 合并 / `signatureAndroidParams` 顺序还原出 JS 实际会发出的请求
（输出含完整 `url`、`query`、`body`、`headers`，与 `Runner.kt` 里的期望字符串一一对应）：

```powershell
node scripts/native-library-tests/verify-vectors.cjs
```

> 脚本只读本地 `api/`（需要 `api/node_modules` 已安装），不联网、不写文件；测试凭据均为假值。
> 修改 `NativeLibrary.kt` 的请求构造后，重跑本脚本并与 `Runner.kt` 的向量对照即可。

## 未覆盖（需要 Android 环境 / 真机）

- `HttpURLConnection` 实际发送、超时、错误文案、非 2xx/非 JSON 处理；
- `org.json` 响应解析（`data.info[]`、`data.songs[]`、`list_info.count`、`status`/`error_code`/`error_msg`）；
- `toggleLike` / `addToPlaylist` 的状态机与 `MoeKoeLibrary:changed` 事件（`PlayerModule.sleepObserver`）；
- `share` 的 `Intent` / chooser；`NativeLibraryModule` 的 RN 桥；`NativePlayerPrefs` 的 SharedPreferences 读写；
- `PlayerPackage.kt` 注册与整体 App 编译。

以上由 lead 统一构建与真机验证。

## 编译与运行（由 lead 统一执行；本次按约定未运行 `kotlinc` / `gradle`）

`NativeLibrary.kt` / `NativePlayerPrefs.kt` 的签名引用 `android.content.Context`、`android.content.Intent`、
`android.util.Log`、`org.json`，所以**编译**时需把 Android SDK 的 `android.jar` 放进 classpath。
`NativeLibrary.kt` 还引用同模块 `PlayerModule` 的 `sleepObserver` / `emitNativeEvent` / `resolverSession`；
独立回归时用 `TestPlayerStub.kt` 提供最小桩（**不要**与真实 `PlayerModule.kt` 一起编译）。
`NativeLibraryModule.kt` / `PlayerPackage.kt` 依赖 React Native，不参与本回归。

```powershell
$repo = "D:\Desktop\MAKE\MoeKoeMusic-Mobile"
$sdk = "C:\Users\Administrator\AppData\Local\Android\Sdk\platforms\android-36\android.jar"  # 按本机 SDK 调整
kotlinc -cp "$sdk" `
  "$repo\native\android\player\NativeLibrary.kt" `
  "$repo\native\android\player\NativePlayerPrefs.kt" `
  "$repo\scripts\native-library-tests\TestPlayerStub.kt" `
  "$repo\scripts\native-library-tests\Runner.kt" `
  -include-runtime -d "$repo\scripts\native-library-tests\library-tests.jar"
# 运行时带上 android.jar：Runner 不调用其中任何方法，仅为 JVM 解析 NativeLibrary 的符号。
java -cp "$repo\scripts\native-library-tests\library-tests.jar;$sdk" com.moekoe.music.player.RunnerKt
```

预期输出：23 行 `PASS <测试名>`，最后一行 `23/23 passed`（退出码 0）。
