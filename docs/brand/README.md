# Brand files

The Money Redux logo: "money" with a red REDUX rubber stamp over its end, and an "m" app icon with a stamped R.
All lettering is converted to outlines, so no font needs to be installed.

| File | Use |
|---|---|
| `logo-light.svg`, `logo-light.png` | Logo on light backgrounds (transparent background) |
| `logo-dark.svg`, `logo-dark.png` | Logo on dark backgrounds (transparent background) |
| `icon-dark.svg`, `icon-512.png`, `icon-192.png`, `icon-64.png` | App icon (PWA manifest, installers, docs) |
| `icon-light.svg` | App icon for places that need a light tile |
| `apple-touch-icon.png` | 180 px home-screen icon for iOS and iPadOS |
| `app.ico` | Windows installer, launcher and shortcuts (16 to 256 px) |
| `favicon.svg`, `favicon.ico`, `favicon-32.png`, `favicon-16.png` | Browser tab icon; at this size the stamp is a plain red mark |

## Colours

| | Light | Dark |
|---|---|---|
| Background | `#FAFAF7` | `#141A22` |
| "money" | `#4A5361` | `#F2F0EA` |
| Stamp | `#D93A2F` | `#FF5A4E` |
| Icon tile and letter | `#1C2430` / `#F2F0EA` (dark), `#FAFAF7` / `#1C2430` (light) | |
| Icon stamp | `#E2443A` | |

## Fonts

Space Grotesk Bold ("money", "m") and Oswald Bold (the stamp), both under the SIL Open Font License 1.1, which allows
using their outlines in a logo. The logos have a light "worn ink" filter on the stamp. The logo PNGs are rendered in Chrome so they keep it;
renderers without SVG filters show the SVGs with a clean stamp.

## Rebuilding

`make_brand.py` regenerates every file from the fonts in a checkout of github.com/google/fonts:

```
git clone --depth 1 --filter=blob:none --sparse https://github.com/google/fonts && (cd fonts && git sparse-checkout set ofl/spacegrotesk ofl/oswald)
pip install -r docs/brand/requirements.txt
python3 docs/brand/make_brand.py fonts docs/brand
```

`make_brand.py` renders the logo PNGs without the filter; re-render `logo-light.png` and `logo-dark.png` from their SVGs
in a browser (1000 px wide, transparent background) to keep the worn edge.

Microsoft Money is a trademark of Microsoft Corporation; this logo uses none of its artwork or lettering.
