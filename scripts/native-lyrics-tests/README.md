# NativeLyrics 纯逻辑回归

`Runner.kt` 覆盖 `native/android/player/NativeLyrics.kt` 中不依赖 Android Context 的纯逻辑：

| 测试组 | 覆盖点 |
|---|---|
| `parseLrc` | 普通 LRC、一行多时间戳、`[mm:ss.xx]` / `[mm:ss.xxx]` / `[mm:ss]` / `[mm:ss:xx]` / `[m:s.x]`、fraction 换算（JS 口径：1/2 位 ×10、3 位 ×1）、CRLF/LF、孤立 `\r` 不拆行、BOM/NBSP 等 JS trim 字符、空行/元数据/无时间戳/纯时间戳行跳过、文本内部空格与方括号保留、行内嵌时间戳、稳定排序、只去相邻精确重复（`A,B,A` 保留第三个 `A`）、重复时间戳去重、时间边界与越界格式拒绝 |
| `activeIndex` | 空列表、早于首行、正好等于首行/中间/末行、行间、晚于末行、单行、首行 0ms、重复时间戳取最后一个、`Long.MIN_VALUE`/`Long.MAX_VALUE`、40 行乱序+重复时间戳解析后逐毫秒对照线性扫描、`parseLrc → activeIndex` 串联 |
| `resolveLoad` | 网络成功（含同内容刷新）→ 优先新结果且 `persist=true`；网络 null/空/纯空白/解析为空 → 回退磁盘且 `persist=false`；两边皆无 → 空列表且不落盘；网络无序 LRC 经 `parseLrc` 排序后返回 |

## 未覆盖（需要 Android 环境）

`load` 的 Android 部分——`context.filesDir/lyrics/<hash>.json` 读写、原子替换（tmp + rename）、损坏 JSON 回退、内存 LRU、`NativeSongResolver.fetchLyrics` 与 `PlayerModule.resolverSession` 接线——依赖真实 `Context` 与 `org.json`，本 Runner 不触达；这些路径由源码审阅与集成构建/真机验证覆盖。Runner 仅调用 `parseLrc` / `activeIndex` / `resolveLoad`，运行时不会执行任何 Android 或 `org.json` 方法。

## 编译与运行（由 lead 统一执行）

`NativeLyrics.kt` 的契约签名引用 `android.content.Context`、使用 `android.util.Log` 与 `org.json`，所以**编译**时需把 Android SDK 的 `android.jar` 放进 classpath；`Runner.kt` 本身不引用任何 Android API。示例（Windows，按本机 SDK 调整版本号）：

```powershell
$repo = "D:\Desktop\MAKE\MoeKoeMusic-Mobile"
$androidJar = "C:\Users\Administrator\AppData\Local\Android\Sdk\platforms\android-36\android.jar"
kotlinc -cp "$androidJar" `
  "$repo\native\android\player\NativeLyrics.kt" `
  "$repo\scripts\native-lyrics-tests\Runner.kt" `
  -include-runtime -d "$repo\scripts\native-lyrics-tests\lyrics-tests.jar"
# 运行时带上 android.jar：Runner 不调用其中的方法，仅为避免 JVM 校验 NativeLyrics 类时解析符号失败。
java -cp "$repo\scripts\native-lyrics-tests\lyrics-tests.jar;$androidJar" com.moekoe.music.player.RunnerKt
```

预期输出：23 行 `PASS <测试名>`，最后一行 `23/23 passed`（退出码 0）。

> 说明：按协作约定，本次未运行 `kotlinc` / `gradle`，以上命令与预期结果由 lead 统一执行验证。
