# Retention editor source and ownership

The original editor adaptation follows Reverb v0.1.2, commit
`3e16f8ddb78dca15df4b436d34d330801ce83ffd`, `SettingsScreen.kt:2258–2352`, and
AndroidX foundation/ui/ui-text 1.11.2. `native-retention-input-provenance.json`
retains the release source and extracted-oracle hashes, transformations, upstream
source URLs and individual entry hashes.

`SettingsRetentionInputView` is the app adapter over
`smallthingz.ui.reverb.settings.ReverbRetentionInputView`. It maps `RetentionMode`
to the shared enum and forwards:

```kotlin
bind(rawString, mode, bufferLabel, environment, requestFocus, readCurrentRaw, onRawChanged)
```

The surrounding Settings owner controls drafts, validation, normalization and durable
writes. The editor owns text, selection, composition and focus; rebinding updates
callbacks without creating a second Settings state owner.

## Source contracts

- Time's Ascii and Size's Decimal modes are keyboard hints, not character filters.
  Raw pasted/IME characters and newlines belong to the draft. The released style
  is 34sp/40sp Normal bodyLarge with −1.1sp tracking, chrome.ink and a primary cursor.
- `BasicTextField.kt:759–825` separates owner value from callback deduplication.
  `EditProcessor.kt:53–86` clamps selection and commits composition on external
  replacement. Rejected edits restore the accepted raw value without disabling the
  field or adding character validation.
- The focus request is keyed to the Boolean request value. Detachment/disposal
  cancels pending work; layout or resume alone must not create another request.
- Foundation `EditorInfo.android.kt:40–146` supplies Done, NO_FULLSCREEN,
  FORCE_ASCII for Time, Time-only text AUTO_CORRECT, and selection/surrounding text.
  Default Done hides the keyboard without clearing focus.
- Foundation `RecordingInputConnection.android.kt:158–204` applies queued commands
  only when batch depth returns to zero. Callbacks follow selection/composition
  updates; closing discards an unfinished batch. Attributed overloads and replaceText
  must preserve the same batch boundary.

## Retained fixture boundary

`ReleasedRetentionEditorOracle.kt` and `NativeRetentionInputParityProbe.kt` remain
in `app/src/reliability/java/app/smallthingz/reverb/`. The current-UI reliability
build pins the oracle in `scripts/reliability.gradle`.

The static A/B covers six unfocused text/layout cases and records exact pixel
comparison, repeat stability and visible geometry. Native InputConnection diagnostics
check raw-character retention, rejection, selection-only edits and batching. These
checks do not establish real system IME delivery, focused cursor/blink behavior,
selection handles/toolbar/magnifier, hardware-key policy or editable accessibility
parity. Diagnostic source layout cannot substitute for actual native geometry.
