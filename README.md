# Dashboard app

A small Android app that shows the dashboard full-screen and updates it by itself.

- The app is a shell: a full-screen web view plus an updater. You build and install it **once**.
- Every dashboard change after that (new screens, fixes, new plane pictures) is a new HTML file that you **publish**. The app downloads it on its own.
- Each download must be signed with your private key, which lives only on your computer. Anything else, including a tampered file from a hacked host, is refused.
- A new version runs on trial. If it doesn't report "running" within 2 minutes, or fails to start twice, the app goes back to the last good version and skips the bad one.
- Your settings (address, teams, stocks, Google connection) are kept by the app and carry over from version to version.

```
SkylightDashboard/
  app/                     the Android app (build this once)
    src/main/assets/dashboard.html     built-in copy, used until the first update arrives
    src/main/res/values/update_config.xml   update address + your public key
  docs/                    what GitHub Pages publishes: manifest.json + dashboard-NN.html
  tools/make_keys.py       run once: makes your signing key
  tools/release.py         run per update: signs and publishes a new version
```

## One-time setup

You need Python 3 with `pip install cryptography`, Git, a free GitHub account, and Android Studio.

1. **Make the GitHub repository.** On github.com, create a new **public** repository named `skylight-dashboard`. Push this folder to it.
   - Public is what makes hosting free (GitHub Pages).
   - Nothing private is in here: the dashboard file holds no settings, keys or addresses, and `.gitignore` keeps your signing key out.
2. **Turn on GitHub Pages.** In the repository, go to Settings → Pages. Set Source to *Deploy from a branch*, choose branch `main` and folder `/docs`, then Save. Your update address is then `https://YOUR-GITHUB-NAME.github.io/skylight-dashboard/manifest.json`.
3. **Make your signing key** (once, ever):
   ```
   python3 tools/make_keys.py
   ```
   Back up `tools/signing_key.pem` somewhere safe, such as a password manager's secure notes. If it's lost, you'll have to rebuild and reinstall the app with a new key.
4. **Fill in `app/src/main/res/values/update_config.xml`:**
   - `update_manifest_url`: the address from step 2.
   - `update_public_key`: the one line in `tools/public_key.txt`.
5. **Publish the first version** so the address works:
   ```
   python3 tools/release.py ~/Downloads/skylight-dashboard-v101.html "First app release (Mutiny OS alpha 1.0)"
   git add -A && git commit -m "Dashboard v101" && git push
   ```
6. **Build the app.** Open this folder in Android Studio. Let it sync, and accept its offers to update Gradle or plugin versions. Then choose Build → Build App Bundle(s) / APK(s) → Build APK(s).
   - For a release build that keeps updating smoothly, sign the APK with your own keystore (Build → Generate Signed App Bundle / APK).
   - Reuse the same keystore for any later app rebuilds.

Getting the app onto a particular device follows that device's own rules for installing apps. This project doesn't cover it.

## Each new dashboard version

1. Get the new file (for example `skylight-dashboard-v83.html`). Every release has a higher `APP_VERSION` than the one before.
2. Publish it:
   ```
   python3 tools/release.py ~/Downloads/skylight-dashboard-v83.html "CFP bracket fixes"
   git add -A && git commit -m "Dashboard v83" && git push
   ```
3. That's it. The tablet checks when the app starts and every 6 hours. It loads the new version at a quiet moment, never during a leave alert or while Settings is open.
   - To get it sooner, go to Settings → App & updates → **Check for updates now**.
   - GitHub Pages can take a few minutes to publish after a push.

`release.py` also copies the new file into the app as its built-in version, so a future rebuild of the app starts current.

## When the app itself needs rebuilding

Rarely: only for changes to the shell (`app/src/main/java/...`), such as a new permission. Raise `versionCode` in `app/build.gradle`, build, and install it the same way you did the first time. Your settings and downloaded versions stay.

## Good to know

- **Requirements:** Android 8.0 or newer, and a reasonably current Android System WebView (Chrome 80 or later). I don't know what the tablet ships with, so check both.
- **Sound:** Android may still want one tap on the screen after the app starts before the leave-alert chime can play.
- **The Back button** closes the app and returns to whatever was underneath.
- **Settings are per app:** settings entered in a web browser on another device don't come across. Enter them once in the app.
- **If a release is bad:** publish a fixed one with a higher number. The tablet also protects itself, because a version that fails to start is rolled back automatically.
