package app.smallthingz.nativecomponents.reverb;

import org.junit.Test;
import static app.smallthingz.nativecomponents.reverb.OnboardingForwardPaint.*;
import static org.junit.Assert.assertSame;

public final class OnboardingForwardPaintTest {
    @Test public void pagingKeepsTheReadyOrQuietForwardPaintWhileFinishDisablesBothActions() {
        for (boolean admitted : new boolean[]{false, true}) {
            for (int page = 0; page < 3; page++) {
                for (boolean emphasized : new boolean[]{false, true}) {
                    OnboardingForwardPaint active = from(true, emphasized);
                    assertSame(emphasized ? EMPHASIZED : QUIET, forAction(active, false, page, admitted, !emphasized));
                    assertSame(page == 0 ? DISABLED : EMPHASIZED, forAction(active, true, page, admitted, false));
                    OnboardingForwardPaint finishing = from(false, emphasized);
                    assertSame(DISABLED, forAction(finishing, false, page, admitted, true));
                    assertSame(DISABLED, forAction(finishing, true, page, admitted, true));
                }
            }
        }
    }

    @Test public void independentFooterItemsRetainTheirOwnEnabledAndEmphasisValues() {
        for (boolean back : new boolean[]{false, true}) {
            assertSame(DISABLED, forAction(null, back, 2, false, true));
            assertSame(EMPHASIZED, forAction(null, back, 2, true, true));
            assertSame(QUIET, forAction(null, back, 2, true, false));
        }
    }
}
