# Details

Back to the [README](../README.md).

## Screens

| | |
|---|---|
| ![Zephyr remote, connected and playing a demo title](screenshots/zephyr-main.png) | ![Movies folder with sample titles](screenshots/zephyr-movies.png) |
| ![Zephyr settings](screenshots/zephyr-settings.png) | ![Feedback screen](screenshots/zephyr-feedback.png) |

## How it works

- Zephyr Player runs on your PC and plays movies from a folder you choose.
- You pair the phone app with the Player once, using a short code shown on the PC.
- The phone then controls playback, and can start a movie from the phone or from the PC.
- Zephyr VLC Remote lets the phone control VLC on the PC. This connection is separate from a BingeMote connection; set it up under VLC PC in the phone app's Settings.
- The connection details between phone and PC are in [protocol.md](protocol.md).

## Privacy

The phone and the PC talk to each other directly over your home network. The phone connects to Zephyr Player and Zephyr VLC Remote over HTTPS. VLC's own web remote on the PC is a separate plain-HTTP interface. Keep both devices on the same trusted network and never forward their ports to the internet.

## Known limits

- Under development. Not ready for public use yet. Use BingeMote for now.
- The phone and the PC must be on the same Wi-Fi.

## Building

The Android app is a Gradle project (module `android/`). The Windows apps are the .NET projects under `windows/`. The CI workflows `build.yml` and `windows.yml` in `.github/workflows/` show the exact build steps.
