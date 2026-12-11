## Zephyr VLC Remote 1.8.0

**Changed**
- The helper window and the app's colors use the refreshed shared design.
- Removing a phone is now one locked operation, so a second click during a removal can't slip through.
- Pairing codes and the VLC password change now run as locked transactions, so overlapping changes can't leave a half-updated state.

## Zephyr VLC Remote 1.7.1

- Confirmation pop-ups now match the app, with rounded buttons and sizing that fits.

## Zephyr 1.13.4

**Fixed**
- Skip this version is gone from the update pop-up, so every new version is shown.
- Mouse, keyboard, volume and movies now recover by themselves when the PC's media player password changes, instead of making you pair again.
- The app no longer asks you to pair again after a brief PC hiccup or a Wi-Fi change.
- Streaming a movie no longer adds a second silent card to the notification shade when the playback controls are already there.

**Improved**
- The Your PC screen now shows what each connection check is doing while it runs.
- The home screen now tells you when an update for the PC app is ready.

## Zephyr 1.13.3

**Fixed**
- In Movies, the inactive PC or Phone button no longer pokes out from behind the selected one.

## Zephyr 1.13.2

Dialogs, text fields, error text, tiles and corners now match the shared design: rounded dialogs with an accent Update button, rounded text fields and found-PC outline, a softer red for error text, and raised tiles.

**Improved**
- Pairing finishes by itself once the first check succeeds, and lands on the PC screen, Connected.
- The back tile on sub-screens sits at the screen edge, like the other apps.
- Tapping a PC or phone tile in Movies gives the press vibration.
- The streaming notification is now silent and stays out of the status bar.

## Zephyr 1.13.1

Text on accent buttons, including the selected Movies tab, is now always the same dark color for every accent, and muted text matches the shared design.

## Zephyr 1.13.0

Tapping a movie now shows a small spinner on it right away, so you know it is working.

**Improved**
- The movie you tapped shows a spinner while the PC opens VLC and starts the movie, then the app returns to its main screen. Other taps are ignored until then.

## Zephyr 1.12.0

When a movie from your phone will not start, the app now shows the PC's real reason instead of a generic message.

**Fixed**
- Controlling VLC through the PC and playing a movie from your phone did not work in 1.11.3 and 1.11.4. It works again.

## Zephyr 1.11.4

The Movies screen now shows the right connection status for the PC, and Settings shows only the PC name.

## Zephyr 1.11.3

The launcher icon background fills the whole icon again.

## Zephyr 1.11.2

The launcher icon shows the full TV and armchair scene at its usual size.

## Zephyr 1.11.1

The launcher icon stays the Zephyr TV and armchair and no longer looks zoomed in, and the status-bar icon is now the BingeMote remote glyph.

**Fixed**
- The launcher icon no longer looks zoomed in: the Zephyr TV and armchair art now sits correctly inside the adaptive icon, the way it looked in 1.10.3.
- The status-bar icon is now BingeMote's remote-with-waves glyph; the trial TV glyph is saved in the repo artwork for later.
- The Movies screen's folder path is short again on both tabs: the phone tab shows the folder name (like "-Movies/-New"), the PC tab shows its last two folders (like "Desktop/Movies"), instead of the full path.
- The VLC Remote helper for Windows (1.5.1) gets the current couch artwork as its icon, centered in the box. Update the helper with the app.

## Zephyr 1.11.0

A new icon, and a round of fixes carried over from BingeMote for playing movies from your phone on VLC.

**Fixed**
- Picking a subtitle in the first seconds of a phone-served movie no longer gets wiped as the title settles.
- The lock-screen playback bar no longer vanishes while VLC opens a phone-served movie, and it shows the name you gave the file.
- VLC shows your saved file name for phone-served movies that have no title tag of their own.

**Improved**
- New launcher icon.
- Trial status-bar icon for this version.
- The VLC Remote helper for Windows (1.5.0) shares only a stable identifier for what's playing, never the file path. Update the helper with the app.

## Zephyr 1.8.0

Pick your accent color. Settings has a new Accent color card with orange as the default and nine more to choose from.

**Improved**
- Pairing follows the same steps as the VLC remote, and says plainly when a pairing can't be confirmed instead of showing a check mark.
- Settings now lines up with the Home top bar.
- The Home play button is a clean white triangle.

## Zephyr 1.7.0

Pairing now shows a clear message if the connection can't be saved. The top bar now matches on Home, Movies and Settings, and switching from Phone to PC no longer leaves the phone's list on screen.

## Zephyr 1.5.0

Zephyr now has the same updated foundations as BingeMote 1.14: the same screens, controls and playback, with Zephyr's own icon, name and PC connection.

**Improved**
- Rebuilt on current Android foundations; unused code is stripped, so the app is smaller.
- Movies: when the PC's movies folder changes, the phone follows the PC's setting instead of keeping a stale copy.
- Movies and the reconnect banner refill by themselves once the PC answers again.
- Settings and subtitle sheets keep their place and state when revisited.
- Mouse movement is smoother and subtitles load reliably with Zephyr Player and VLC.
- Switching between Zephyr and VLC keeps each one's own connection and subtitles.

**Fixed**
- Pairing saves all at once and rolls back if anything fails, so you can't end up half-paired. Existing Zephyr pairings and settings are kept.
- Connection and pairing handling on unstable Wi-Fi; play and pause no longer miss after reconnecting.

Zephyr no longer imports pairings from BingeMote. A fresh install pairs on its own: open Setup and pair once.

This update can't be installed from inside Zephyr 1.4.0. Install it once manually; later updates work in the app.

## Zephyr 1.2.0

- The PC helper is now Zephyr VLC Remote: your pairings carry over on the PC, and the phone retargets itself once. If mouse, keyboard or PC volume stop answering after the update, open Setup and pair once more.
- Find my PC is faster and safer: both player generations are found at once, and the phone never sends your pairing to a PC it re-finds by name alone - a PC at a new address asks for a quick re-pair instead.
- Movies keep playing in the background and stop on their own 5 minutes after the movie really ends, with a Stop button on the notification. Subtitle picks, lock-screen skip labels and the folder browser work with Zephyr Player too.
- Fixes: pair-again messages clear after re-pairing, volume taps while muted can't stay muted, errors read like plain sentences, and the brand color matches the player.
- Update checks are kinder: a leftover downloaded update is cleaned up, and an offline check no longer mutes the next one for 6 hours.

## Zephyr 1.1.0

- Zephyr is now a separate Android app named Zephyr, with its green chair/TV icon. It installs beside BingeMote rather than replacing it. Pair Zephyr with your PC separately.
- Switch between VLC PC and Zephyr PC from the quiet source selector on the main screen. Playback, volume, subtitles, fullscreen and lock-screen controls follow the selected player.
- Settings keeps orange source buttons on the left, with plain connection details on the right and gray Not paired text. The phone movie browser shows the selected folder path.
- Settings labels Primary skip buttons and Secondary skip buttons. Each set uses the same interval forward and back. Defaults are 10 seconds primary and 30 seconds secondary; valid saved choices stay unchanged.
- Primary choices are 5, 10, 15, and 30 seconds. Secondary choices are 15 and 30 seconds, and 1, 2, and 3 minutes.
- Zephyr uses its own update channel so BingeMote recovery updates cannot replace it.

If you installed the earlier Zephyr update that replaced BingeMote, install the BingeMote 1.12 recovery first. Do not uninstall it or clear its data. Then install this separate Zephyr app.
## Zephyr 1.0

- Control Zephyr Player or VLC from the same phone remote, with separate PC connections.
- Browse movies on your PC or stream movies and subtitles from your phone.
- Keep the familiar playback, mouse and keyboard controls, with a new integrated player on the PC.
