# Row indication source contract

The original adaptation follows AndroidX material-ripple 1.11.2 and Material3
1.4.0. The Apache-2.0 license is retained in `LICENSE-2.0.txt`.

- Source archive: https://dl.google.com/dl/android/maven2/androidx/compose/material/material-ripple-android/1.11.2/material-ripple-android-1.11.2-sources.jar
- Archive SHA-256: `65b50cad7a19b27d55e319536478069bef9e7b185c55a5363f8660fcef7bab93`.
- Material3 1.4.0 `Material3Ripple.kt` SHA-256: `4553848987696d7158587b4df50a941c043c6fe3c843a6c7e4f42df5930f2a2f`.

These are upstream pins, not hashes of the current implementation.

## Drawing and interaction contract

| Source | Contract |
| --- | --- |
| Material3 Ripple.kt:74–83,270–302; ColorScheme.contentColorFor:1064–1091 | Bounded indication uses the resolved inherited content color, including color-role equality precedence. Controls with `indication=null` have no ripple. |
| StateTokens.kt | Press alpha is a replacement alpha of 0.10. |
| RippleAnimation.kt:168–177; RippleHostView:165–188 | Radius is `sqrt(width² + height²) / 2 + 10dp`, rounded with `roundToInt`; update radius, color, then bounds. |
| RippleHostView:143–153,259–261 | Use the accepted row-local press location. Platform drawable states are pressed+enabled or empty; hover/focus belong to the separate state layer. |
| RippleHostView:209–257 | Release and cancellation fade out. A state change within 5ms schedules the resting state after 50ms; flush that pending reset before the next state change. The click itself is not delayed. |
| Ripple.kt:433–529 | Latest active interaction wins. Hover/focus/drag alpha is .08/.10/.16; entry lasts 15/45/45ms and exit 15/15/150ms, linearly. Draw content, clipped state layer, then ripple. |
| FloatAnimationSpec:210–223; VectorConverters | Preserve nanosecond fraction arithmetic, `initial*(1-f)+target*f`, delivered-frame interruption and the host's duration scale. |
| RippleHostView:271–343 | Bounded rectangular white mask and `isProjected=false`; the enclosing group owns rounded clipping. |

The input owner controls click, toggle, focus, hit testing and gesture cancellation.
Foundation 1.11.2 `Clickable.kt:2082–2095,2276–2287` and
`Clickable.android.kt:25–40` delay presses for interested parents using the tap
timeout. `Clickable.kt:2138–2182,2192–2220` preserves quick-tap Press→Release and
cancellation before/after the delayed press. `Clickable.kt:669–687,1982–2019`
tracks activation-key presses and cancels them on focus loss;
`Toggleable.kt:285–309` shares that timing. Source hashes are in `INPUT-SOURCE.json`.

Foreground nesting preserves prior foreground → indication → separator. Drawable
invalidations and scheduling follow that callback chain. Detach retires only the
indication's callbacks, delayed press reset and interactions; reattachment restores
visibility and retains valid measured geometry.

The released Compose backend pools at most five ripple hosts. Native foreground
ownership does not by itself establish equivalent cross-row eviction or RenderThread
phase; source contracts alone are not rendered parity evidence.
