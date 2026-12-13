# Reverb UI

## Offline UI preview

From the repository root, with Cargo:

```sh
cargo run --frozen --manifest-path ui/reverb-ui/Cargo.toml --example demo > reverb-demo.html
```

Open `reverb-demo.html` directly in a current browser with CSS `:has()`,
`light-dark()` and native popover support.
The file is self-contained. No server, Android SDK, JavaScript, font downloads,
or WASM loader are needed. Use a phone-sized viewport for the Android layout.
Check Microphone and Notifications to see the Continue emphasis change. Continue
also works without checking them. Switch buffers, try the two Audio toggles,
and use Back to review your choices. Get started opens **Home**. Or append
`#home`, `#library` or `#settings` to the file URL to jump to a settled screen.

- **Home**: switch buffers, tap the centre for a simulated listening pose,
  or move the start marker in the range preview. A buffer turned off in setup
  stays viewable. Its Off control links back to setup instead of simulating
  recording. Save and clear are disabled.
- **Library**: select a sample to expand its waveform. Drag the marker or
  use the arrow keys. Selecting another row collapses the first.
- **Settings**: switch the theme, retention display and sample audio choices.
  Undo resets the controls. Done returns to the originating screen, keeping
  only the open page's temporary choices.

The Rust example pre-renders Android's onboarding chrome, page placement,
Home poses, library header, seek bounds and settings toolbar. It uses local
browser controls with Reverb's English XML labels and fallback palettes.
Each screen uses synthetic sample data, not a running recorder. There are
no OS permission requests, network calls, file access, settings writes or
audio processing. The settings form has only a local reset; submission is
blocked. Motion, platform dialogs and the complete editor are not simulated.

`cargo test --frozen --manifest-path ui/reverb-ui/Cargo.toml --all-targets`
includes the example's offline-route and footer checks. For the separate
UI-only scalar ABI, see [the WASM fixture](wasm/README.md).
