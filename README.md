# Onyx Bubble

A floating bubble for Android. Tap it, type a question, and Claude looks at your screen and tells you what to do.
It runs on your Claude Max plan through Claude Code inside Termux, quietly in the background.

## Pieces
- `app/` — the Android app (bubble, screen capture, setup checklist).
- `app/src/main/assets/bridge.js` — tiny local server the app copies into Termux; it passes your question
  and screenshot to `claude -p` and returns the answer. It only listens on 127.0.0.1 (this phone).
- `.github/workflows/build.yml` — GitHub builds the APK and posts it as a download under Releases → "latest".

## Setup on the phone (once)
1. Install Termux from F-Droid.
2. Open Onyx Bubble → step 2 copies the setup command → paste it in Termux → log in with Claude Max.
3. Tap the permission buttons in Onyx Bubble, then "Start the bubble" and allow screen capture.

Notes: some apps (banking, some government pages) block screenshots and show black. If Termux won't run
commands in the background, give Termux "Display over other apps" in Android settings.
