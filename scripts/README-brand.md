# Reverb brand assets

Edit `app/src/main/icon.svg` for the R paths, shared optical anchor, echo layers and store colors. Android’s adaptive, themed and splash vectors use this geometry. The Android 12+ starting window reveals the echoes over 960 ms and keeps the main R anchored. AndroidX uses a static vector on earlier releases. Both splash themes hand off to the system day/night Reverb host theme.

Run these checks from the Reverb root with Python 3 and a host Rust compiler on `PATH` (or set `RUSTC`).

```sh
python3 -B scripts/generate_brand_assets.py --android-only
python3 -B scripts/generate_brand_assets.py --check --android-only
python3 -B -m unittest discover -s scripts -p test_generate_brand_assets.py
```

The generator reads the checked-out `native-components/platform/common/surface.rs` and runs its palette and grain functions on the host. Android inflates the resulting XML and raw 64×64 grain tile directly from `app/src/main/res`. The launcher applies half opacity to the grain once. API 31 and 34 use Android’s dark dynamic ink and accent roles. Day and night splash resources supply contrasting ink for the window background.

For the 512-pixel Fastlane store PNG, run the generator without `--android-only`. That mode also needs `rsvg-convert`.

The native toolbar loads its round brand from the launcher plate and foreground. Its standard glyphs are the Apache-2.0 [Google Material Rounded Android vectors](https://github.com/google/material-design-icons/tree/10ecc14790612ca8fd164e3f4ffe9c16fc50d5b7/android). Upstream paths and SHA-256 values are in `scripts/toolbar_icon_sources.txt`. The range-export glyph preserves Reverb’s own `ExportRange` artwork.
