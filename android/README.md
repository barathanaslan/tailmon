# Tailmon for Android

A home-screen widget that shows your machines' Tailmon stats on an Android phone.
The phone runs no agent and accepts no connections: it reads the mini agent's `/fleet` summary
(every machine in one report) over Tailscale.

The owner's tailnet rules let the phone reach the mini only on port 8443, so the mini serves the
summary there: `tailscale serve --bg --http=8443 --set-path /fleet http://127.0.0.1:7020/fleet`
(undo: `tailscale serve --http=8443 off`). Serve answers by host name and the phone runs without
MagicDNS, so the app connects to `100.108.255.119:8443` and sends
`Host: barathans-mini.taile11703.ts.net:8443`.

## When it fetches

- Screen off or locked: nothing runs (no timer, no network).
- Another app in front: a local check every 1.5 s, no network.
- Home screen (or the Tailmon app) in front: one fetch every N seconds (default 5).
- One request per update. Tapping the widget fetches at once.

"Is the home screen in front" comes from Usage access. Android's Settings app also
declares a fallback home page, so it is not counted as a launcher.

A foreground service (with a silent notification Android requires) keeps this running;
without one Android would only let a widget update about every 15-30 minutes.

## One-time setup on the phone

1. Install the APK (allow "install unknown apps" for the app you open it with).
2. Open Tailmon and allow the three items: notifications, Usage access, battery unrestricted.
3. Start live widget, then "Add widget to home screen" and stretch it over a page.
4. The source field is `address host-name` (defaults to the mini, above).

## Build

Needs JDK 17 and the Android SDK (`~/Library/Android/sdk` on the mini).

    cd android
    JAVA_HOME=/opt/homebrew/opt/openjdk@17 ./gradlew assembleRelease
    # -> app/build/outputs/apk/release/app-release.apk

Release builds are signed with the key in `~/.config/tailmon-android/` (outside the repo);
keep it, or updates will not install over the old app.
