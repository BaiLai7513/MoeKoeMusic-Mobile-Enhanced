// Optional preview only. Do not register this plugin in app.json until the
// Compose compiler and dependencies have been verified in the app build.
const { withAndroidManifest } = require('@expo/config-plugins');

module.exports = function withComposePlayerPreview(config, { enabled = false } = {}) {
  if (!enabled) return config;
  return withAndroidManifest(config, (mod) => {
    const app = mod.modResults.manifest.application[0];
    const name = 'com.moekoe.music.compose.PlayerPreviewActivity';
    const activities = app.activity || (app.activity = []);
    if (!activities.some((activity) => activity.$['android:name'] === name)) {
      activities.push({ $: { 'android:name': name, 'android:exported': 'false' } });
    }
    return mod;
  });
};
