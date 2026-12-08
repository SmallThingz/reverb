package app.smallthingz.nativecomponents.reverb;

import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static app.smallthingz.nativecomponents.reverb.OnboardingButtonShadow.Kind.*;
import static app.smallthingz.nativecomponents.reverb.OnboardingButtonShadow.Change.*;

public class OnboardingButtonShadowTest {
    private final OnboardingButtonShadow.Interactions state = new OnboardingButtonShadow.Interactions();

    @Test public void releasingTheLatestInteractionRevealsThePreviousOne() {
        assertEquals(RAISE, state.edge(HOVER, true));
        assertEquals(LOWER, state.edge(PRESS, true));
        assertEquals(NONE, state.edge(FOCUS, true));
        assertEquals(NONE, state.edge(PRESS, false));
        assertEquals(RAISE, state.edge(FOCUS, false));
        assertEquals(LEAVE_HOVER, state.edge(HOVER, false));
    }

    @Test public void hoverCanStartAfterPressAndEndBeforeIt() {
        assertEquals(NONE, state.edge(PRESS, true));
        assertEquals(RAISE, state.edge(HOVER, true));
        assertEquals(NONE, state.edge(PRESS, true));
        assertEquals(LOWER, state.edge(HOVER, false));
        assertEquals(NONE, state.edge(HOVER, false));
        assertEquals(NONE, state.edge(PRESS, false));
    }

    @Test public void disablingChangesOnlyAnOutstandingRaisedTarget() {
        state.edge(HOVER, true);
        assertEquals(SNAP_FLAT, state.enabled(false));
        assertEquals(NONE, state.edge(HOVER, true));
        assertEquals(NONE, state.enabled(true));
        assertEquals(NONE, state.edge(HOVER, false));
        state.edge(HOVER, true);
        assertEquals(LEAVE_HOVER, state.edge(HOVER, false));
        assertEquals(NONE, state.enabled(false));
    }

    @Test public void resetDiscardsAllPriorInteractions() {
        state.edge(FOCUS, true);
        state.edge(HOVER, true);
        state.reset();
        assertEquals(NONE, state.edge(HOVER, false));
        assertEquals(RAISE, state.edge(HOVER, true));
        assertEquals(LEAVE_HOVER, state.edge(HOVER, false));
    }
}
