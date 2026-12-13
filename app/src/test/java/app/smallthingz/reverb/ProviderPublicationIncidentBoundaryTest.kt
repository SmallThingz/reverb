package app.smallthingz.reverb

import android.app.Application
import app.smallthingz.reverb.ProviderPublicationBoundaryTest.RenameConsentTerminal
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Each SDK/shadow combination uses its own classloader. Keep these cases in
// a separate test JVM from ordinary provider cases that load the JNI library.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class,
    shadows = [PlaybackSessionOsShadow::class, JournalHostIoShadow::class],
    instrumentedPackages = ["app.smallthingz.reverb.incidentcontextisolated"])
class ProviderPublicationIncidentBoundaryTest {
    private val fixture = ProviderPublicationBoundaryTest()

    @Test fun deniedRenameConsentReachesRepositoryWithoutAnUnexpectedIncident() =
        fixture.renameConsentIncidentBoundary(RenameConsentTerminal.DENIED)

    @Test fun retiredRenameHostReachesRepositoryWithoutAnUnexpectedIncident() =
        fixture.renameConsentIncidentBoundary(RenameConsentTerminal.HOST_RETIRED)

    @Test fun failedRenameConsentLaunchReachesDurableUnexpectedIncidentHistory() =
        fixture.renameConsentIncidentBoundary(RenameConsentTerminal.LAUNCH_FAILED)

    @Test fun acceptedRenameLaunchFailureSurvivesLastHostRetirement() =
        fixture.renameConsentIncidentBoundary(RenameConsentTerminal.LAUNCH_FAILED_THEN_HOST_RETIRED)
}
