# Phreakbyte Console — Android app

Standalone Android wrapper around the web console in `../Web`. Everything
(HTML/JS, fonts) is bundled in the APK and served locally; the app declares
**no INTERNET permission**. Android WebView has no Web Bluetooth, so
`app/src/main/extra-assets/android-bridge.js` shims `navigator.bluetooth`
on top of a native BLE bridge (`PhreakBle.java`, Nordic UART). It also maps
file downloads to `Downloads/`, plus wake-lock and vibrate.

Prebuilt: `dist/PhreakbyteConsole.apk` (minSdk 24, signed with the debug key —
sideload it; re-sign with your own key for distribution).

## Build
Needs JDK 17+, Gradle 8.x and the Android SDK (platform 34, build-tools 34.0.0):

    echo "sdk.dir=/path/to/android-sdk" > local.properties
    gradle assembleRelease      # -> app/build/outputs/apk/release/app-release.apk

The build copies `../Web/*.html|*.js` at build time (the Google Fonts links in
`phreakbyte.html` are swapped for the bundled fonts), so web changes just need a rebuild.
The remote-session/sharing relay needs a network and is not available in the app.
