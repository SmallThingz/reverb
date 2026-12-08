package app.smallthingz.nativecomponents.reverb;

import static android.view.InputDevice.*;
import static android.view.MotionEvent.*;
import static org.junit.Assert.*;

import org.junit.Test;

public final class OnboardingPagerInputAdmissionTest {
    private static final int[] PRESSED = {
        ACTION_DOWN, ACTION_POINTER_DOWN, ACTION_MOVE, ACTION_POINTER_UP, ACTION_UP
    };

    @Test public void mouseAndTouchpadStayWithAndroidForTheWholeStream() {
        for (int action : PRESSED) {
            assertTrue(OnboardingPagerTouchInput.usesFramework(action, SOURCE_MOUSE, false));
            assertTrue(OnboardingPagerTouchInput.usesFramework(action, SOURCE_TOUCHPAD, false));
            assertTrue(OnboardingPagerTouchInput.usesFramework(action, SOURCE_MOUSE | SOURCE_STYLUS, false));
            assertTrue(OnboardingPagerTouchInput.usesFramework(action, SOURCE_TOUCHSCREEN, true));
        }
    }

    @Test public void directTouchAndStylusContinueToReachThePager() {
        for (int action : PRESSED) {
            assertFalse(OnboardingPagerTouchInput.usesFramework(action, SOURCE_TOUCHSCREEN, false));
            assertFalse(OnboardingPagerTouchInput.usesFramework(action, SOURCE_STYLUS, false));
            assertFalse(OnboardingPagerTouchInput.usesFramework(action, SOURCE_UNKNOWN, false));
        }
    }

    @Test public void cancellationAlwaysReachesThePagerAndOtherActionsGoToAndroid() {
        assertFalse(OnboardingPagerTouchInput.usesFramework(ACTION_CANCEL, SOURCE_MOUSE, true));
        assertFalse(OnboardingPagerTouchInput.usesFramework(ACTION_CANCEL, SOURCE_TOUCHSCREEN, false));
        int[] other = { ACTION_SCROLL, ACTION_HOVER_MOVE, ACTION_HOVER_ENTER, ACTION_HOVER_EXIT,
                ACTION_BUTTON_PRESS, ACTION_BUTTON_RELEASE, ACTION_OUTSIDE };
        for (int action : other) {
            assertTrue(OnboardingPagerTouchInput.usesFramework(action, SOURCE_TOUCHSCREEN, false));
            assertTrue(OnboardingPagerTouchInput.usesFramework(action, SOURCE_MOUSE, true));
        }
    }
}
