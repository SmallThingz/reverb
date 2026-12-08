package app.smallthingz.nativecomponents.reverb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import org.junit.Test;

public class OnboardingPagerPointerTest {
    @Test public void replacingBeforeSlopRetainsOnlyTravelByTheOwners() {
        OnboardingPagerPointer pointer = new OnboardingPagerPointer();
        pointer.down(12, 100f, 20f, 0L);
        pointer.move(96.5f, 21f, 0L);
        assertEquals(-1, pointer.replacementIndex(5, 1, 2));
        assertEquals(1, pointer.replacementIndex(12, 0, 3));
        pointer.handOff(5, 200f, 80f);
        assertEquals(5, pointer.id());
        assertEquals(0f, pointer.move(200f, 80f, 0L), 0f);
        assertEquals(-3.5f, pointer.travelX(), 0f);
        assertEquals(1f, pointer.travelY(), 0f);
        assertEquals(-7.5f, pointer.move(192.5f, 80.5f, 0L), 0f);
        assertEquals(-11f, pointer.travelX(), 0f);
        assertEquals(1.5f, pointer.travelY(), 0f);
    }

    @Test public void successiveHandoffsKeepPageTravelSeparateFromTheFinalSnapDirection() {
        for (int sign : new int[]{-1, 1}) {
            OnboardingPagerPointer pointer = new OnboardingPagerPointer();
            pointer.down(4, sign * 10f, 50f, 0L);
            assertEquals(sign * 30f, pointer.move(sign * 40f, 50f, 0L), 0f);
            assertEquals(0, pointer.replacementIndex(4, 2, 3));
            pointer.handOff(7, sign * -100f, 90f);
            assertEquals(sign * 8f, pointer.move(sign * -92f, 90f, 0L), 0f);
            assertEquals(1, pointer.replacementIndex(7, 0, 2));
            pointer.handOff(13, sign * -50f, 5f);
            assertEquals(sign * 6f, pointer.move(sign * -44f, 5f, 0L), 0f);
            assertEquals(sign * 44f, pointer.travelX(), 0f);
            assertEquals(sign * -54f, pointer.upDistanceX(sign * -44f), 0f);
            assertEquals(-45f, pointer.upDistanceY(5f), 0f);
            assertEquals(-1, pointer.replacementIndex(13, 0, 1));
            long firstGesture = pointer.gesture();
            pointer.end();
            assertEquals(-1, pointer.id());
            pointer.down(13, 45f, 30f, 0L);
            org.junit.Assert.assertNotEquals(firstGesture, pointer.gesture());
            assertEquals(0f, pointer.travelX(), 0f);
            assertEquals(0f, pointer.upDistanceY(30f), 0f);
        }
    }

    @Test public void finalUpTimeoutFollowsTheActiveContactAcrossHandoffs() {
        OnboardingPagerPointer pointer = new OnboardingPagerPointer();
        pointer.down(11, 90f, 20f, 100L);
        pointer.move(60f, 20f, 110L);
        pointer.handOff(2, 200f, 90f);
        pointer.move(200f, 90f, 149L); // Stationary replacement is not a move.
        assertTrue(pointer.canFlingAt(150L));
        assertFalse(pointer.canFlingAt(151L));
        pointer.move(200f, 91f, 180L); // Vertical movement is an accepted velocity sample too.
        assertTrue(pointer.canFlingAt(220L));
        assertFalse(pointer.canFlingAt(221L));
        pointer.end();
        assertFalse(pointer.canFlingAt(181L));
        pointer.down(2, 0f, 0f, 400L);
        assertTrue(pointer.canFlingAt(440L));
        assertFalse(pointer.canFlingAt(441L));
    }
}
