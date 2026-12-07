# The NectarLink mark

## Linktou mark (current)

Two dots, one for the phone and one for the PC, joined by one bold orange arc.
File: `linktou-icon.svg`, cream `#FAF8F3`, ink `#1F1E1B`, orange `#E65C00`.
Tagline: Link to you. The old NectarLink mark below is kept for upstream reference only, and must not be used for Linktou builds.

# The NectarLink mark (upstream, kept for reference)

The Waggle Dance: two loops, the phone and the PC, around a drop of nectar,
tilted like the run of a honeybee's waggle dance, which is how bees tell each
other where to find nectar.

| File | What it is |
|---|---|
| `icon.svg` | The full-color app icon: espresso tile, warm glow, honey rim |
| `icon-flat.svg` | The same without the glow and highlights, for flat contexts |
| `icon-mono.svg` | The mark alone in white, for one-color uses (notifications, themed icons) |
| `icon-512.png` | `icon.svg` at 512 × 512 |

The apps draw the mark themselves from the same geometry:
`desktop/app/src/mark.rs` (the Windows icon, tray and notifications at every
size) and `android/app/src/main/res/drawable/ic_launcher_*.xml` and
`ic_notification.xml`.

Colors (Honey palette, `docs/design/tokens.json`): tile `#2C1600`, glow
`#693C00`, phone loop `#FFF8F3`, PC loop `#FFDDB8`, nectar and rim `#FFB95F`.

The name and the mark are covered by the [trademark policy](../../TRADEMARKS.md).
