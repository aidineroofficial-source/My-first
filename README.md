# Onyx Mapper

Map a Flydigi Vader 5 Pro to on-screen touch controls on Android (no root).

- `server/` — engine started over ADB (`app_process`): reads the controller from /dev/input, injects multi-touch.
- App — live controller view, floating bubble, drag-and-drop layout editor over the game, per-game profiles.
