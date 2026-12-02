# Native UI sources

The app’s original native UI adaptations follow Reverb v0.1.2, commit `3e16f8ddb78dca15df4b436d34d330801ce83ffd`. Reverb project code and artwork retain their repository license.

- Capture status, feedback, scrolling, and Library row and fine-seek motion draw on AndroidX Compose UI, Foundation and Animation 1.11.2. Capture transitions adapt `EnterExitTransition.kt`. The Android Open Source Project adaptations retain their Apache-2.0 notices.
- Settings toolbar, calibration actions and indeterminate progress draw on AndroidX Material3 1.4.0. The About dialog follows Reverb’s layout and GitHub artwork and uses AndroidX-derived renderer, palette and input behavior.
- Library sheet and toolbar origins are documented with their current owners. [Sheets](library-sheets/SOURCE.md) · [Library shell](library/SHELL-SOURCE.md)
- The shared icon and brand artwork have separate license attribution. [Icons](icons/SOURCE.md) · [Brand](brand/README.md)
