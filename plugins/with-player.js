/**
 * Expo config plugin —— 注册原生播放器
 *
 * 背景：`npx expo prebuild` 会**清空整个 android/ 目录**，手写在
 * `android/app/src/main/java/...` 里的 Kotlin 源码会连同目录一起被删掉。
 * 因此原生源码统一放在项目根目录的 `native/android/`，由本插件在 prebuild
 * 阶段拷回 android/，并在 manifest / MainApplication 里完成注册。
 *
 * 本插件做四件事：
 * 1. 拷贝 `native/android/**` → `android/app/src/main/java/**`
 * 2. AndroidManifest 声明 MusicPlayerService（必须带
 *    `androidx.media3.session.MediaSessionService` 的 intent-filter，
 *    系统 / 车机 / Android Auto 才找得到）
 * 3. MainApplication 的 `PackageList(this).packages.apply { }` 里注册 PlayerPackage
 * 4. 还原签名用的 debug.keystore（否则 prebuild 会换成新随机密钥，老用户无法覆盖升级）
 */
const fs = require('fs');
const path = require('path');
const {
  withAndroidManifest,
  withMainApplication,
  withDangerousMod,
  withAppBuildGradle,
  withProjectBuildGradle,
} = require('@expo/config-plugins');

const SERVICE_NAME = 'com.moekoe.music.player.MusicPlayerService';
const COMPOSE_PREVIEW_NAME = 'com.moekoe.music.compose.PlayerPreviewActivity';
const PACKAGE_CLASS = 'com.moekoe.music.player.PlayerPackage';
const NATIVE_SRC_REL = path.join('native', 'android', 'player');
const COMPOSE_SRC_REL = path.join('native', 'android', 'compose');
const COMPOSE_MARKER = 'with-player-compose-preview';
// Separate from src/main: disabling the flag excludes stale generated files without deleting them.
const COMPOSE_SOURCE_SET = 'src/composePlayerPreview/java';
const COMPOSE_DEST_REL = path.join('android', 'app', COMPOSE_SOURCE_SET, 'com', 'moekoe', 'music', 'compose');
const COMPOSE_COMPILER = 'org.jetbrains.kotlin:compose-compiler-gradle-plugin:2.1.20';
const JAVA_DEST_REL = path.join(
  'android',
  'app',
  'src',
  'main',
  'java',
  'com',
  'moekoe',
  'music',
  'player'
);
const KEYSTORE_SRC_REL = path.join('native', 'android', 'keystore', 'debug.keystore');
const KEYSTORE_DEST_REL = path.join('android', 'app', 'debug.keystore');
const PKG_MARKER = 'with-player-package';

/** 1) 把暂存的原生源码拷回 android/ */
function composeBlock(section, lines) {
  return [`// >>> ${COMPOSE_MARKER}:${section}`, ...lines, `// <<< ${COMPOSE_MARKER}:${section}`].join('\n');
}

function updateComposeBlock(contents, section, enabled, anchor, lines, indent = '') {
  const eol = contents.includes('\r\n') ? '\r\n' : '\n';
  const existing = new RegExp(`^${indent}// >>> ${COMPOSE_MARKER}:${section}\\r?\\n[\\s\\S]*?^${indent}// <<< ${COMPOSE_MARKER}:${section}(?:\\r?\\n|$)`, 'gm');
  const cleaned = contents.replace(existing, '');
  if (!enabled) return cleaned;
  if (!anchor.test(cleaned)) throw new Error(`[with-player] Cannot configure Compose: ${section}`);
  const block = composeBlock(section, lines).split('\n').map((line) => indent + line).join(eol);
  return cleaned.replace(anchor, (match) => `${match}${block}${eol}`);
}

function configureComposeRoot(contents, enabled) {
  return updateComposeBlock(contents, 'compiler', enabled,
    /^    classpath\(['"]org\.jetbrains\.kotlin:kotlin-gradle-plugin['"]\)[ \t]*\r?\n/m,
    [`classpath("${COMPOSE_COMPILER}")`], '    ');
}

function configureComposeApp(contents, enabled) {
  contents = updateComposeBlock(contents, 'plugin', enabled,
    /^apply plugin: ['"]org\.jetbrains\.kotlin\.android['"][ \t]*\r?\n/m,
    ['apply plugin: "org.jetbrains.kotlin.plugin.compose"']);
  contents = updateComposeBlock(contents, 'features', enabled, /^android\s*\{[ \t]*\r?\n/m,
    ['buildFeatures { compose true }', `sourceSets.main.java.srcDir('${COMPOSE_SOURCE_SET}')`], '    ');
  return updateComposeBlock(contents, 'dependencies', enabled, /^dependencies\s*\{[ \t]*\r?\n/m, [
    'implementation "androidx.activity:activity-compose:1.10.1"',
    'implementation "androidx.compose.ui:ui-android:1.9.3"',
    'implementation "androidx.compose.foundation:foundation-android:1.9.3"',
    'implementation "androidx.compose.runtime:runtime-android:1.9.3"',
    // Same Material3 artifact as @expo/ui; the cache has the AAR but may lack repository metadata.
    'implementation "androidx.compose.material3:material3-android:1.5.0-alpha17"',
    'implementation "org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2"',
  ], '    ');
}

function composeGradleMod(transform, enabled) {
  return (cfg) => {
    if (cfg.modResults.language !== 'groovy') {
      if (!enabled) return cfg;
      throw new Error('[with-player] Compose preview requires Groovy Gradle files');
    }
    cfg.modResults.contents = transform(cfg.modResults.contents, enabled);
    return cfg;
  };
}

function withPlayerSources(config, composeEnabled) {
  return withDangerousMod(config, [
    'android',
    async (cfg) => {
      const projectRoot = cfg.modRequest.projectRoot;
      const srcDir = path.join(projectRoot, NATIVE_SRC_REL);
      const destDir = path.join(projectRoot, JAVA_DEST_REL);

      if (!fs.existsSync(srcDir)) {
        throw new Error(`[with-player] 找不到原生源码目录: ${srcDir}`);
      }

      fs.mkdirSync(destDir, { recursive: true });

      // Deterministic Media3 reorder planner is part of the player source set.
      const reorderPlan = 'PlaylistReorderPlan.kt';
      const reorderPlanPath = path.join(srcDir, reorderPlan);
      if (fs.existsSync(reorderPlanPath)) fs.copyFileSync(reorderPlanPath, path.join(destDir, reorderPlan));
      const copied = [];
      for (const name of fs.readdirSync(srcDir)) {
        if (!name.endsWith('.kt') && !name.endsWith('.java')) continue;
        fs.copyFileSync(path.join(srcDir, name), path.join(destDir, name));
        copied.push(name);
      }

      if (copied.length === 0) {
        throw new Error(`[with-player] ${srcDir} 里没有 .kt/.java 文件`);
      }

      console.log(`[with-player] 已拷贝 ${copied.length} 个原生源文件: ${copied.join(', ')}`);

      // Compose 全屏预览：源码与播放器一起由 Expo prebuild 同步，绝不在 android/ 手改。
      const composeSrc = path.join(projectRoot, COMPOSE_SRC_REL);
      const composeDest = path.join(projectRoot, COMPOSE_DEST_REL);
      if (composeEnabled) {
        if (!fs.existsSync(path.join(composeSrc, 'PlayerPreviewActivity.kt'))) {
          throw new Error('[with-player] Missing PlayerPreviewActivity.kt');
        }
        fs.mkdirSync(composeDest, { recursive: true });
        for (const name of fs.readdirSync(composeSrc)) {
          if (name.endsWith('.kt') || name.endsWith('.java')) {
            fs.copyFileSync(path.join(composeSrc, name), path.join(composeDest, name));
          }
        }
      }
      return cfg;
    },
  ]);
}

/** 2) 声明 MediaSessionService */
function withPlayerService(config, composeEnabled) {
  return withAndroidManifest(config, (cfg) => {
    const application = cfg.modResults.manifest.application?.[0];
    if (!application) {
      throw new Error('[with-player] AndroidManifest 中没有 <application>');
    }

    application.service = application.service || [];
    const already = application.service.some(
      (entry) => entry.$?.['android:name'] === SERVICE_NAME
    );
    if (!already) application.service.push({
      $: {
        'android:name': SERVICE_NAME,
        'android:exported': 'true',
        'android:foregroundServiceType': 'mediaPlayback',
      },
      'intent-filter': [
        {
          action: [{ $: { 'android:name': 'androidx.media3.session.MediaSessionService' } }],
        },
      ],
    });

    // Compose 预览 Activity 仅同应用内部可启动，和 MediaSession 共用播放器。
    if (application.activity) {
      application.activity = application.activity.filter((entry) => entry.$?.['android:name'] !== COMPOSE_PREVIEW_NAME);
    }
    if (composeEnabled) {
      application.activity = application.activity || [];
      application.activity.push({ $: { 'android:name': COMPOSE_PREVIEW_NAME, 'android:exported': 'false' } });
    }
    return cfg;
  });
}

/** 3) 注册 PlayerPackage */
function withPlayerPackage(config) {
  return withMainApplication(config, (cfg) => {
    if (cfg.modResults.language !== 'kt') {
      throw new Error(
        `[with-player] 仅支持 Kotlin 版 MainApplication，当前是 "${cfg.modResults.language}"`
      );
    }

    const contents = cfg.modResults.contents;
    if (contents.includes(PKG_MARKER)) {
      return cfg;
    }

    const anchor = 'PackageList(this).packages.apply {';
    if (!contents.includes(anchor)) {
      throw new Error(`[with-player] MainApplication 中找不到锚点: ${anchor}`);
    }

    cfg.modResults.contents = contents.replace(
      anchor,
      `${anchor}\n            // ${PKG_MARKER}\n            add(${PACKAGE_CLASS}())`
    );

    return cfg;
  });
}

/**
 * 4) 还原调试签名用的 debug.keystore
 *
 * **现在只影响本地调试构建**：正式包从 1.0.4 起改用独立的 release 密钥签名，
 * 调试密钥不再决定发布包的身份，因此**不再纳入版本管理**。
 *
 * `expo prebuild` 会清空 android/ 并生成新的随机调试密钥；本地若存在
 * `native/android/keystore/debug.keystore` 就原样拷回（保持本地调试构建可覆盖安装），
 * 不存在则由 prebuild 自己生成 —— 两者都不影响正式发布包。
 */
function withDebugKeystore(config) {
  return withDangerousMod(config, [
    'android',
    async (cfg) => {
      const projectRoot = cfg.modRequest.projectRoot;
      const src = path.join(projectRoot, KEYSTORE_SRC_REL);
      const dest = path.join(projectRoot, KEYSTORE_DEST_REL);

      if (!fs.existsSync(src)) {
        console.warn(
          `[with-player] 未找到 ${src}，将沿用 prebuild 生成的随机密钥（签名会变，老用户无法覆盖安装）`
        );
        return cfg;
      }

      fs.mkdirSync(path.dirname(dest), { recursive: true });
      fs.copyFileSync(src, dest);
      console.log('[with-player] 已还原 debug.keystore（保证 APK 签名跨版本一致）');
      return cfg;
    },
  ]);
}

module.exports = function withPlayer(config) {
  const composeEnabled = process.env.MOEKOE_COMPOSE_PLAYER_PREVIEW === '1';
  const configured = withDebugKeystore(
    withPlayerPackage(withPlayerService(withPlayerSources(config, composeEnabled), composeEnabled))
  );
  return withAppBuildGradle(
    withProjectBuildGradle(configured, composeGradleMod(configureComposeRoot, composeEnabled)),
    composeGradleMod(configureComposeApp, composeEnabled)
  );
};
