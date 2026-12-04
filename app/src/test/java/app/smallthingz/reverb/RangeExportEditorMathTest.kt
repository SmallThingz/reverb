package app.smallthingz.reverb

import smallthingz.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35], application = android.app.Application::class,
    shadows = [HomeClearServiceShadow::class], instrumentedPackages = ["app.smallthingz.reverb.ReverbService"])
class RangeExportEditorMathTest : HomeEndpointFixture() {
    @Test
    fun blobMorphUsesMeasuredRendererGeometryExactly() {
        assertEquals(0.330f, rangeBlobBaseRadiusFraction(active = true, enabled = true, activity = 0f), 0.000001f)
        assertEquals(0.348f, rangeBlobBaseRadiusFraction(active = true, enabled = true, activity = 1f), 0.000001f)
        assertEquals(0.1843f, rangeBlobBaseRadiusFraction(active = false, enabled = true, activity = 1f), 0.000001f)
        assertEquals(0.1796f, rangeBlobBaseRadiusFraction(active = false, enabled = false, activity = 1f), 0.000001f)

        val source = rangeMorphSourceGeometry(
            rootBoundsInRoot = Rect(10f, 20f, 1010f, 2020f),
            blobBoundsInRoot = Rect(210f, 320f, 810f, 920f),
            active = true,
            enabled = true,
            activity = 0f,
        )!!
        assertEquals(396f, source.bodyDiameterPx, 0.0001f)
        assertEquals(500f, source.centerXInLocalPx, 0.0001f)
        assertEquals(600f, source.centerYInLocalPx, 0.0001f)

        assertEquals(0.4f, rangeBlobMorphStartScaleX(200f, 500f), 0.0001f)
        val renderedSource = rangeMorphSourceGeometry(
            rootBoundsInRoot = Rect(10f, 20f, 610f, 820f),
            blobBoundsInRoot = Rect(160f, 220f, 460f, 520f),
            active = false,
            enabled = true,
            activity = 0f,
            renderedBaseRadiusFraction = 0.25f,
        )!!
        assertEquals(150f, renderedSource.bodyDiameterPx, 0.0001f)

        assertEquals(200f / 146f, rangeBlobMorphStartScaleY(200f, 146f), 0.0001f)
        assertEquals(-150f, rangeBlobMorphTranslation(0f, 100f, 250f), 0.0001f)
        assertEquals(-75f, rangeBlobMorphTranslation(0.5f, 100f, 250f), 0.0001f)
        assertEquals(0f, rangeBlobMorphTranslation(1f, 100f, 250f), 0.0001f)
        assertTrue(RANGE_BLOB_MORPH_HANDOFF_PROGRESS in 0.05f..0.10f)
        assertEquals(128, rangeWaveformRenderPointCount(512, 0.5f))
        assertEquals(256, rangeWaveformRenderPointCount(512, 0.9f))
        assertEquals(512, rangeWaveformRenderPointCount(512, 1f))
    }

    @Test
    fun subMinimumTimelineNeverInventsAudioPastTheRealEnd() {
        openRange(.02f.toDouble())
        assertEquals(.02f, endpoint(true).toFloat(), 0f)
        assertTrue(moveTo(.01f))
        assertEquals(RangeEditValues(0f, .02f), values())
        select(true)
        resize(.05)
        assertEquals(RangeEditValues(0f, .02f), values())
    }

    @Test
    fun rangeBoundariesPushEachOther_andPreserveMinimumRange() {
        openRange(100.0)
        fun checkMove(start: Float, end: Float, editEnd: Boolean, request: Float, lower: Float, upper: Float) {
            setValues(start, end)
            select(editEnd)
            assertTrue(moveTo(request))
            assertEquals(lower, values().startSeconds, .0001f)
            assertEquals(upper, values().endSeconds, .0001f)
        }
        checkMove(20f, 80f, false, 79.99f, 79.99f, 80.04f)
        checkMove(20f, 80f, true, 20.01f, 19.96f, 20.01f)
        checkMove(99.95f, 100f, true, 90f, 89.95f, 90f)
        checkMove(0f, .05f, false, 10f, 10f, 10.05f)
        checkMove(20f, 80f, false, -50f, 0f, 80f)
        checkMove(20f, 80f, true, 150f, 20f, 100f)
    }

    @Test
    fun selectionDurationMovesActiveBoundary_andDefaultsCleanlyToStartSemantics() {
        openRange(100.0)
        fun checkResize(end: Boolean, request: Double, lower: Float, upper: Float) {
            setValues(20f, 80f)
            select(end)
            resize(request)
            assertEquals(RangeEditValues(lower, upper), values())
        }
        checkResize(false, 25.0, 55f, 80f)
        checkResize(true, 25.0, 20f, 45f)
        checkResize(false, 500.0, 0f, 80f)
        checkResize(true, 500.0, 20f, 100f)
    }

    @Test
    fun selectionDurationWheel_pinsOwnerAndCanInvalidateDelayedCommit() {
        val values = RangeEditValues(startSeconds = 30f, endSeconds = 80f)
        var interaction = RangeDurationWheelInteraction().begin(RangeEditTarget.START)
        assertTrue(interaction.active)
        assertEquals(1L, interaction.generation)
        assertEquals(RangeEditTarget.START, interaction.target)
        assertEquals(RangeEditTarget.START, interaction.commitTarget())

        val committed = resizeRangeSelectionDuration(
            values = values,
            target = requireNotNull(interaction.commitTarget()),
            requestedDurationSeconds = 25f,
            durationSeconds = 100f,
        )
        assertEquals(55f, committed.values.startSeconds, 0f)
        assertEquals(80f, committed.values.endSeconds, 0f)

        interaction = interaction.invalidateCommit()
        assertTrue(interaction.active)
        assertEquals(RangeEditTarget.START, interaction.target)
        assertEquals(null, interaction.commitTarget())

        interaction = interaction.end()
        assertFalse(interaction.active)
        assertEquals(null, interaction.target)
        assertEquals(1L, interaction.generation)
        interaction = interaction.begin(RangeEditTarget.END)
        assertEquals(2L, interaction.generation)
    }

    @Test
    fun markerInputBeforeRedraw_preservesPendingWheelCommit() {
        var interaction = RangeDurationWheelInteraction().begin(RangeEditTarget.START)
        var values = RangeEditValues(30f, 80f)
        var lastTarget = RangeEditTarget.START
        var cancellations = 0
        var auditions = 0
        val gesture = RangeInputGesture(
            interactionAllowed = { true },
            durationInteraction = { interaction },
            onCancel = { cancellations++ },
        )

        assertFalse(gesture.perform {
            interaction = interaction.invalidateCommit()
            lastTarget = RangeEditTarget.END
            values = adjustRangeEditTarget(values, lastTarget, 90f, 100f).values
        })
        assertFalse(gesture.finish { auditions++ })
        assertEquals(RangeEditTarget.START, lastTarget)
        assertEquals(RangeEditValues(30f, 80f), values)
        assertEquals(1, cancellations)
        assertEquals(0, auditions)

        values = resizeRangeSelectionDuration(
            values, requireNotNull(interaction.commitTarget()), 25f, 100f,
        ).values
        interaction = interaction.end()
        assertEquals(RangeEditValues(55f, 80f), values)
        assertFalse(interaction.active)
    }

    @Test
    fun wheelTakeoverDuringMarkerDrag_revokesResumeAndCannotReviveOldGesture() {
        var interaction = RangeDurationWheelInteraction()
        var values = RangeEditValues(30f, 80f)
        var resumeAfterScrub = true
        var cancellations = 0
        var resumes = 0
        val gesture = RangeInputGesture(
            interactionAllowed = { true },
            durationInteraction = { interaction },
            onCancel = { cancellations++; resumeAfterScrub = false },
        )
        assertTrue(gesture.perform {
            values = adjustRangeEditTarget(values, RangeEditTarget.START, 35f, 100f).values
        })

        interaction = interaction.begin(RangeEditTarget.START)
        assertFalse(gesture.perform {
            interaction = interaction.invalidateCommit()
            values = adjustRangeEditTarget(values, RangeEditTarget.START, 40f, 100f).values
        })
        assertEquals(RangeEditTarget.START, interaction.commitTarget())
        assertEquals(RangeEditValues(35f, 80f), values)
        assertFalse(resumeAfterScrub)

        interaction = interaction.end()
        assertFalse(gesture.finish { resumes++ })
        assertFalse(gesture.perform { error("retired gesture must remain terminal") })
        gesture.cancel()
        assertEquals(1, cancellations)
        assertEquals(0, resumes)

        val nextGesture = RangeInputGesture({ true }, { interaction }, { error("new gesture is admitted") })
        assertTrue(nextGesture.perform {
            values = adjustRangeEditTarget(values, RangeEditTarget.START, 40f, 100f).values
        })
        assertTrue(nextGesture.finish { resumes++ })
        assertEquals(RangeEditValues(40f, 80f), values)
        assertEquals(1, resumes)
    }

    @Test
    fun markerTerminalRechecksWheelOwnerAndExplicitAdmission() {
        for (wheelTakeover in listOf(true, false)) {
            var interaction = RangeDurationWheelInteraction()
            var enabled = true
            var cancellations = 0
            var auditions = 0
            val gesture = RangeInputGesture(
                interactionAllowed = { enabled },
                durationInteraction = { interaction },
                onCancel = { cancellations++ },
            )
            assertTrue(gesture.perform {})
            if (wheelTakeover) interaction = interaction.begin(RangeEditTarget.END) else enabled = false

            assertFalse(gesture.finish { auditions++ })
            assertFalse(gesture.finish { auditions++ })
            assertEquals(1, cancellations)
            assertEquals(0, auditions)
            if (wheelTakeover) assertEquals(RangeEditTarget.END, interaction.commitTarget())
        }
    }

    @Test
    fun cancelledMarkerGesture_neverRunsNormalFinallyAction() {
        var resumeAfterScrub = true
        var cancellations = 0
        val gesture = RangeInputGesture(
            interactionAllowed = { true },
            durationInteraction = { RangeDurationWheelInteraction() },
            onCancel = { cancellations++; resumeAfterScrub = false },
        )
        assertTrue(gesture.perform {})
        gesture.cancel()
        assertFalse(gesture.finish { error("cancelled release must not resume or audition") })
        gesture.cancel()
        assertFalse(resumeAfterScrub)
        assertEquals(1, cancellations)
    }

    @Test
    fun uninterruptedMarkerGesture_keepsActionsAndOneNormalTerminal() {
        val events = mutableListOf<String>()
        val gesture = RangeInputGesture({ true }, { RangeDurationWheelInteraction() }, { events += "cancel" })
        assertTrue(gesture.perform { events += "select" })
        assertTrue(gesture.perform { events += "edit" })
        assertTrue(gesture.finish { events += "release" })
        assertFalse(gesture.finish { events += "duplicate release" })
        gesture.cancel()
        assertEquals(listOf("select", "edit", "release"), events)
    }

    @Test
    fun completedWheelInteractionBetweenMarkerCallbacks_retiresOldOriginAndAllowsFreshGestures() {
        for (commitDuration in listOf(false, true)) {
            for (releaseIsNextEvent in listOf(false, true)) {
                var interaction = RangeDurationWheelInteraction()
                var values = RangeEditValues(30f, 80f)
                var resumeAfterScrub = true
                var cancellations = 0
                val oldGesture = RangeInputGesture(
                    interactionAllowed = { true },
                    durationInteraction = { interaction },
                    onCancel = { cancellations++; resumeAfterScrub = false },
                )
                assertTrue(oldGesture.perform {
                    values = adjustRangeEditTarget(values, RangeEditTarget.START, 35f, 100f).values
                })

                // Integer-detent generic scroll completes without a suspended marker event.
                // Profile/unchanged interactions still take ownership even without a value commit.
                interaction = interaction.begin(RangeEditTarget.START)
                if (commitDuration) {
                    values = resizeRangeSelectionDuration(
                        values, requireNotNull(interaction.commitTarget()), 25f, 100f,
                    ).values
                }
                interaction = interaction.end()
                assertFalse(interaction.active)
                val wheelValues = values
                if (releaseIsNextEvent) {
                    assertFalse(oldGesture.finish { error("old marker must not resume or audition") })
                    assertFalse(oldGesture.perform { error("old marker must remain terminal") })
                } else {
                    assertFalse(oldGesture.perform {
                        interaction = interaction.invalidateCommit()
                        values = adjustRangeEditTarget(values, RangeEditTarget.START, 40f, 100f).values
                    })
                    assertFalse(oldGesture.finish { error("old marker must not resume or audition") })
                }
                assertEquals(wheelValues, values)
                assertFalse(resumeAfterScrub)
                assertEquals(1, cancellations)

                val retainedGeneration = interaction.generation
                repeat(2) {
                    val freshGesture = RangeInputGesture(
                        interactionAllowed = { true },
                        durationInteraction = { interaction },
                        onCancel = { error("fresh marker must be admitted") },
                    )
                    assertTrue(freshGesture.perform {
                        interaction = interaction.invalidateCommit()
                        values = adjustRangeEditTarget(
                            values, RangeEditTarget.START, values.startSeconds + 1f, 100f,
                        ).values
                    })
                    assertTrue(freshGesture.finish {})
                }
                assertEquals(wheelValues.startSeconds + 2f, values.startSeconds, 0f)
                assertEquals(retainedGeneration, interaction.generation)
            }
        }
    }

    @Test
    fun selectionDurationWheelLimit_respectsFixedOppositeBoundary() {
        openRange(900.0)
        setValues(120f, 600f)
        select(false)
        assertEquals(600.0, requireNotNull(wheel()).maximum, 0.0)
        select(true)
        assertEquals(780.0, requireNotNull(wheel()).maximum, 0.0)
    }

    @Test
    fun selectionDurationWheelLimit_usesStricterReachabilityOrExportLimit() {
        for (cap in listOf(10_000.0, 500.5)) {
            val bounds = NativeHomeDurationBounds(3600.0, 0f, 600f, false, cap)
            assertEquals(minOf(600.0, cap), bounds.maximum, 0.0)
        }
    }

    @Test
    fun wheelReachabilityLimit_matchesDurationClampSoImpossibleElevenMinutesCannotBeShown() {
        openRange(600.0)
        select(false)
        assertEquals(600.0, NativeHomeDurationBounds(600.0, 0f, 600f, false, 10_000.0).maximum, 0.0)
        assertEquals(600.0, requireNotNull(wheel()).maximum, 0.0)
        resize(660.0)
        assertEquals(600.0, endpoint(true) - endpoint(false), 0.0)
    }

    @Test
    fun boundaryCursorPreview_playsForwardFromStart_andLeadInToEnd() {
        assertEquals(
            BoundaryCursorPreviewWindow(10f, 30f),
            boundaryCursorPreviewWindow(10f, 30f, endBoundaryActive = false),
        )
        assertEquals(
            BoundaryCursorPreviewWindow(27f, 30f),
            boundaryCursorPreviewWindow(10f, 30f, endBoundaryActive = true),
        )
        assertEquals(
            BoundaryCursorPreviewWindow(28.5f, 30f),
            boundaryCursorPreviewWindow(28.5f, 30f, endBoundaryActive = true),
        )
    }

    @Test
    fun fineTuneHasNearZeroDeadZoneAndAggressiveHorizontalEdges() {
        assertEquals(0f, rangeFineTuneTimelineRate(0f, 0f), 0f)
        assertTrue(rangeFineTuneTimelineRate(0.006f, 0f) > 0f)
        assertTrue(rangeFineTuneTimelineRate(-0.006f, 0f) < 0f)
        val near = rangeFineTuneTimelineRate(0.05f, 0f)
        val middle = rangeFineTuneTimelineRate(0.5f, 0f)
        val edge = rangeFineTuneTimelineRate(1f, 0f)
        assertTrue(middle > near * 2f)
        assertTrue(edge > middle * 8f)
    }

    @Test
    fun fineTuneVerticalAxisControlsPrecisionAndSpeed() {
        val center = rangeFineTuneTimelineRate(0.45f, 0f)
        val fastUp = rangeFineTuneTimelineRate(0.45f, -0.65f)
        val preciseDown = rangeFineTuneTimelineRate(0.45f, 0.65f)
        assertTrue(fastUp > center * 2f)
        assertTrue(preciseDown < center * 0.35f)
        assertTrue(rangeFineTuneTimelineRate(-0.45f, -0.65f) < -center * 2f)
    }

    @Test
    fun fineTuneMovementIsTimelineRelative() {
        val shortDelta = rangeFineTuneDeltaSeconds(
            horizontalPull = 0.6f,
            verticalPull = 0f,
            durationSeconds = 30f,
            dtSeconds = 0.25f,
        )
        val longDelta = rangeFineTuneDeltaSeconds(
            horizontalPull = 0.6f,
            verticalPull = 0f,
            durationSeconds = 300f,
            dtSeconds = 0.25f,
        )
        assertTrue(shortDelta > 0f)
        assertEquals(shortDelta * 10f, longDelta, 0.0001f)
        assertEquals(
            shortDelta / 30f,
            longDelta / 300f,
            0.000001f,
        )
    }


    @Test
    fun fineTuneShuttleRateUsesActualSourceTimeVelocity() {
        val short = rangeFineTuneShuttleRate(0.50f, 0f, 20f)
        val long = rangeFineTuneShuttleRate(0.50f, 0f, 200f)
        assertTrue(short > 0f)
        assertEquals(short * 10f, long, 0.0001f)
        assertEquals(-short, rangeFineTuneShuttleRate(-0.50f, 0f, 20f), 0.0001f)
        assertTrue(rangeFineTuneShuttleRate(0.50f, -0.65f, 20f) > short)
        assertTrue(rangeFineTuneShuttleRate(0.50f, 0.65f, 20f) < short)

        val shortClipEdge = rangeFineTuneShuttleRate(1f, 0f, 20f)
        val longClipEdge = rangeFineTuneShuttleRate(1f, 0f, 200f)
        assertTrue(shortClipEdge in 1f..1.3f)
        assertTrue(shuttleAudibleSpeed(shortClipEdge) in 1f..1.03f)
        assertTrue(longClipEdge > 3f)
        assertTrue(shuttleAudibleSpeed(longClipEdge) < longClipEdge)
    }

    @Test
    fun fineAdjustAudioTargetTracksSelectedBoundaryAndHonorsBounds() {
        val values = RangeEditValues(startSeconds = 10f, endSeconds = 30f)
        assertEquals(10.25f, projectRangeFineSeekPosition(
            position = FineSeekPosition(),
            values = values,
            target = RangeEditTarget.START,
            pendingDeltaSeconds = 0.25f,
            durationSeconds = 40f,
        ).toFloat(), 0.0001f)
        assertEquals(39.95f, projectRangeFineSeekPosition(
            position = FineSeekPosition(),
            values = values,
            target = RangeEditTarget.START,
            pendingDeltaSeconds = 100f,
            durationSeconds = 40f,
        ).toFloat(), 0.0001f)
        assertEquals(0.05f, projectRangeFineSeekPosition(
            position = FineSeekPosition(),
            values = values,
            target = RangeEditTarget.END,
            pendingDeltaSeconds = -100f,
            durationSeconds = 40f,
        ).toFloat(), 0.0001f)
    }

    @Test
    fun fineTunePuckKeepsLargeHitTargetAndSeparatesTapFromDrag() {
        assertEquals(24f, RANGE_FINE_TUNE_PUCK_RADIUS_DP, 0f)
        assertEquals(32f, RANGE_FINE_TUNE_PUCK_HIT_RADIUS_DP, 0f)
        assertTrue(rangeFineTunePuckContains(100f, 100f, 100f, 100f, 32f))
        assertTrue(rangeFineTunePuckContains(124f, 100f, 100f, 100f, 32f))
        assertFalse(rangeFineTunePuckContains(133f, 100f, 100f, 100f, 32f))
        assertFalse(rangeFineTuneMovementExceedsSlop(3f, 4f, 8f))
        assertTrue(rangeFineTuneMovementExceedsSlop(7f, 7f, 8f))
    }

    @Test
    fun fineTunePuckTracksTouchXWithoutVisualGain() {
        val width = 200f
        val travel = 80f
        val pointerX = 142f
        val pull = rangeFineTuneHorizontalTouchPull(pointerX, width, travel)
        val puckX = width * 0.5f + pull * travel
        assertEquals(pointerX, puckX, 0.0001f)

        val beyondRight = rangeFineTuneHorizontalTouchPull(199f, width, travel)
        val clampedPuckX = width * 0.5f + beyondRight * travel
        assertTrue(clampedPuckX < 199f)
        assertEquals(180f, clampedPuckX, 0.0001f)
    }

    @Test
    fun fineTuneSeekGainIsSeparateFromPuckGeometry() {
        assertEquals(0.5f, rangeFineTuneSeekPull(0.31f), 0.0001f)
        assertEquals(1f, rangeFineTuneSeekPull(0.80f), 0f)
        val vertical = rangeFineTuneVerticalDragPull(
            startRawVertical = 0f,
            dragDeltaY = 30f,
            verticalTravel = 40f * 2.35f,
        )
        assertTrue(vertical < 0.35f)
    }

    @Test
    fun fineTuneVerticalForceFieldGetsStifferNearHorizontalEdges() {
        val rawY = 0.9f
        val centerY = rangeFineTuneConstrainedY(rawY, 0f)
        val edgeY = rangeFineTuneConstrainedY(rawY, 0.95f)
        assertTrue(centerY > 0f)
        assertTrue(edgeY > 0f)
        assertTrue(edgeY < centerY)
        assertTrue(rangeFineTuneConstrainedY(-rawY, 0.95f) < 0f)
    }

    @Test
    fun fineTuneVerticalDragRemainsRelativeAndLowSensitivity() {
        assertEquals(
            -0.22f,
            rangeFineTuneVerticalDragPull(-0.22f, 0f, 40f),
            0f,
        )
        assertEquals(
            -0.02f,
            rangeFineTuneVerticalDragPull(-0.22f, 8f, 40f),
            0.0001f,
        )
    }
}
