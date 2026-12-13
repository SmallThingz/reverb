# Reverb UI

## Offline first-run preview

From the repository root, with Cargo:

```sh
cargo run --frozen --manifest-path ui/reverb-ui/Cargo.toml --example demo > reverb-demo.html
```

Open `reverb-demo.html` directly in a current browser with CSS `:has()` support.
The file is self-contained. No server, Android SDK, JavaScript, font downloads,
or WASM loader are needed. Use a phone-sized viewport for the Android layout.
Check Microphone and Notifications to see the Continue emphasis change. Continue
also works without checking them. Switch buffers, try the two Audio toggles,
and use Back to review your choices.

This is a presentation preview, not an installer or recorder. The Rust example
pre-renders the three settled onboarding pages from the Android chrome and
layout projections plus the app's English XML strings. It uses native browser
text, links, and form controls with Reverb's fallback light and dark colors.
The permission rows represent a device where storage access is already
available. All toggles are simulated and Get started ends the preview.
No OS requests, network calls, settings writes or audio processing run.
Android-specific motion, dynamic colors, expanded settings and native
permission dialogs are not simulated.

`cargo test --frozen --manifest-path ui/reverb-ui/Cargo.toml --all-targets`
includes the example's offline-route and footer checks. For the separate
UI-only scalar ABI, see [the WASM fixture](wasm/README.md).
