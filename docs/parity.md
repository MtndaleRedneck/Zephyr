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
- BingeMote notification glyph final art (1.22.2-1.22.4 iterations) is BingeMote's own; Zephyr
  runs its own approved trial glyph. Review at the next glyph decision.

## Done (this update, Zephyr 1.11.1)

- Movies path line shortened with slashes on both tabs (from BingeMote 1.22.1/1.23.0).
- AutomaticOnlySetupTest uniqueTexts flake fix (from BingeMote c26bf74).
- Launcher icon switched to the BingeMote icon; the Zephyr 1.11.0 art is saved under
  artwork/zephyr-icon-1.11.0/ for future use.
