# BingeMote / Zephyr parity list

Standing rule (owner, 2026-12-03): any fix or change made in one app that also applies to the
other, because the code is shared or identical, is saved here for the other app's next update.
Both directions: BingeMote -> Zephyr and Zephyr -> BingeMote.

## Pending for the other app

(nothing pending right now)

## Deferred for both (from the 2026-12-03 review rounds, next updates)

- C1: playlistUsable latches off across a helper update until re-pair; the code comment over-asserts.
  Most relevant on the old-helper -> new-helper upgrade path.
- C3: an empty {} playlist answer is cached per plid.
- C4: lastPlid/lastUri are not updated atomically.
- S1: the HMAC key is known to an adopted phone via /vlc/adopt.
- S4: the "$" trailing-newline anchor in helper validation.

## Done (this update, Zephyr 1.11.1)

- Movies path line shortened with slashes on both tabs (from BingeMote 1.22.1/1.23.0).
- AutomaticOnlySetupTest uniqueTexts flake fix (from BingeMote c26bf74).
- Launcher icon: kept the Zephyr 1.11.0 TV-and-armchair art and fixed the adaptive-icon
  zoom (foreground padded into the safe zone, background full-bleed), per the owner's
  2026-12-03 decision reversing the BingeMote-icon swap. 1.11.0 layers and the trial
  glyph's source art are saved under artwork/zephyr-icon-1.11.0/.
- Status-bar notification glyph switched to BingeMote's final glyph (1.22.2-1.22.4
  iterations, from BingeMote a9f5297); the Zephyr trial TV glyph is saved under artwork/zephyr-icon-1.11.0/.
