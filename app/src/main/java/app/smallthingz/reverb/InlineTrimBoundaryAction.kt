package app.smallthingz.reverb

/** The same Rust projection drives the rendered buttons and live action check. */
internal fun inlinePlayerFacts(prepared: Boolean, trimMode: Boolean, saving: Boolean,
    released: Boolean, visible: Boolean, resumed: Boolean): Int =
    (if (prepared) 1 else 0) or (if (trimMode) 2 else 0) or (if (saving) 4 else 0) or
        (if (released) 8 else 0) or (if (visible) 16 else 0) or (if (resumed) 32 else 0)

internal fun inlinePlayerChrome(facts: Int) = LibraryRouter.route(0x504c0000, facts)

// Only target/preparation history survives a change to the discrete player facts.
internal fun inlinePlayerBinding(facts: Int, previous: Int) =
    LibraryRouter.route(0x504c0003, facts or (previous and 0x70000))

internal fun inlineTrimBoundaryActionAllowed(
    prepared: Boolean,
    trimMode: Boolean,
    saving: Boolean,
    released: Boolean,
    visible: Boolean,
    resumed: Boolean,
    gestureActive: Boolean,
): Boolean = inlinePlayerChrome(inlinePlayerFacts(prepared, trimMode, saving, released, visible, resumed) or
    (if (gestureActive) 64 else 0)) and 1 != 0
