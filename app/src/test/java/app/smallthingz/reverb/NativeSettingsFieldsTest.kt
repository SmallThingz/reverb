package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

/** Build a single revision just like the native Settings owner. */
internal fun resolveNativeSettingsRestoredDraft(
    draft: SettingsUiDraft,
    routes: List<InputRouteMode>,
    sources: List<AudioSourceMode> = AudioSourceMode.availableModes(),
    fallbackRate: Int = 48_000,
): SettingsUiDraft = NativeSettingsAudioOptions(draft.snapshot.sampleRate, routes, fallbackRate, sources).resolve(draft)

class NativeSettingsFieldsTest {
    private val routes = listOf(InputRouteMode.AUTO)
    private val sources = listOf(AudioSourceMode.MIC)
    private val base = SettingsSnapshot(
        format = ExportFormat.WAV, codec = ExportCodec.PCM_16,
        source = AudioSourceMode.MIC, channelMode = ChannelMode.MONO,
        route = InputRouteMode.AUTO, sampleRate = 48_000,
    )

    @Test fun projectedReadoutsKeepTheMountedModeAndFullWidthInactiveValuesNeverBleedThrough() {
        val sample = base.copy(sampleRate = 524288, sampleFormat = PcmSampleFormat.PCM_8,
            channelMode = null, oneShotRetentionTime = 1, loopingRetentionTime = 3,
            oneShotRetentionSizeBytes = 524288L * 90 + 524287, loopingRetentionSizeBytes = Long.MAX_VALUE)
        assertEquals("1", sample.retentionReadout(RetentionMode.TIME, true))
        assertEquals("2", sample.retentionReadout(RetentionMode.TIME, false))
        assertEquals("1.5", sample.retentionReadout(RetentionMode.SIZE, true))
        assertEquals(formatRetentionMinutesEstimate(Long.MAX_VALUE / 524288), sample.retentionReadout(RetentionMode.SIZE, false))
        val extreme = sample.copy(retentionMode = RetentionMode.SIZE, channelMode = ChannelMode.STEREO,
            sampleRate = Int.MAX_VALUE, sampleFormat = PcmSampleFormat.PCM_FLOAT,
            oneShotRetentionTime = Int.MAX_VALUE, loopingRetentionTime = -1, oneShotRetentionSizeBytes = -1)
        assertEquals((1L shl 43).toString(), extreme.retentionReadout(RetentionMode.TIME, true))
        assertEquals("0", extreme.retentionReadout(RetentionMode.TIME, false))
        assertEquals("0", extreme.retentionReadout(RetentionMode.SIZE, true))
        assertEquals("0", sample.copy(sampleRate = 0).retentionReadout(RetentionMode.SIZE, false))
    }

    @Test fun audioResolutionKeepsTheFourExactNormalizedRetentionFields() {
        val raw = NativeSettingsStoredConfiguration(ExportFormat.WAV, AppThemeMode.SYSTEM,
            RetentionConfiguration(RetentionMode.SIZE, Long.MAX_VALUE, 4097, -1, Long.MAX_VALUE),
            PcmSampleFormat.PCM_16, InputRouteMode.AUTO, AudioSourceMode.VOICE_CALL, ChannelMode.MONO,
            0, null, 5, false, 30, SilenceGatePreferenceSnapshot(null, SilenceGateConfig()), null, null)
        val options = NativeSettingsAudioOptions(0, routes, 32000, sources)
        val draft = options.baseline(raw).normalized
        assertEquals(32000, draft.snapshot.sampleRate)
        assertEquals(AudioSourceMode.MIC, draft.snapshot.source)
        assertEquals(Int.MAX_VALUE, draft.snapshot.oneShotRetentionTime)
        assertEquals(0, draft.snapshot.loopingRetentionTime)
        assertEquals(SettingsUiDraft.normalized(draft.snapshot), draft)
    }

    @Test fun restoredRateAndDisplayedOrderingMatchTheReleasedListIncludingCustomAndInvalidInput() {
        val standard = standardSampleRates()
        val inputs = standard + listOf(Int.MIN_VALUE, -1, 0, 1, 7351, 44099, 44101, 123456, 655351, Int.MAX_VALUE)
        for (requested in inputs) for (fallback in inputs) {
            val preferred = requested.takeIf { it > 0 } ?: fallback
            val expected = if (preferred <= 0) standard else
                listOf(preferred) + standard.reversed().filter { it > preferred } + standard.filter { it < preferred }
            val options = NativeSettingsAudioOptions(requested, routes, fallback, sources)
            assertEquals(expected, options.rates)
            val draft = SettingsUiDraft.normalized(base.copy(sampleRate = requested))
            assertEquals(expected.first(), options.resolve(draft).snapshot.sampleRate)
        }
    }

    @Test fun unrelatedEditsReuseAllFiveFieldsButNeverKeepStaleLabelsChoicesOrSelections() {
        var locale = "old"
        val labels = RecordingChoiceContent { "$locale:$it" }
        val options = NativeSettingsAudioOptions(48000, routes, sources = sources)
        val first = labels.bind(base, options)
        assertSame(first, labels.bind(base.copy(quickSaveEnabled = !base.quickSaveEnabled), options))
        assertEquals("old:${R.string.sample_rate_label}", first.rate.label)
        assertEquals("old:${AudioSourceMode.MIC.labelRes}", first.source.optionLabel(AudioSourceMode.MIC))
        assertEquals("44.1 kHz", first.rate.optionLabel(44100))
        val other = NativeSettingsAudioOptions(48000, InputRouteMode.entries, sources = AudioSourceMode.entries)
        val changed = labels.bind(base, other)
        assertNotSame(first, changed)
        assertSame(other.routes, changed.route.options)
        assertSame(other.sources, changed.source.options)
        for (next in listOf(base.copy(channelMode = ChannelMode.STEREO), base.copy(sampleRate = 44100),
            base.copy(sampleFormat = PcmSampleFormat.PCM_FLOAT), base.copy(source = AudioSourceMode.DEFAULT),
            base.copy(route = InputRouteMode.BUILTIN_MIC))) {
            val previous = labels.bind(base, other)
            val frame = labels.bind(next, other)
            assertNotSame(previous, frame)
            assertEquals(next.channelMode, frame.channels.selected)
            assertEquals(next.sampleFormat, frame.format.selected)
            assertEquals(next.sampleRate, frame.rate.selected)
            assertEquals(next.source, frame.source.selected)
            assertEquals(next.route, frame.route.selected)
        }
        val before = labels.bind(base, other)
        locale = "new"
        labels.invalidateLabels()
        val after = labels.bind(base, other)
        assertNotSame(before, after)
        assertEquals("new:${R.string.sample_rate_label}", after.rate.label)
        assertEquals("new:${AudioSourceMode.MIC.labelRes}", after.source.optionLabel(AudioSourceMode.MIC))
        assertEquals("44.1 kHz", after.rate.optionLabel(44100))
    }

    @Test fun restoringFieldsRetainsAllFourRawStringsAndExactBackingValues() {
        val saved = SettingsUiDraft.normalized(base.copy(
            oneShotRetentionTime = 123, oneShotRetentionSizeBytes = 4097,
            loopingRetentionTime = 456, loopingRetentionSizeBytes = 8193,
        )).copy(oneShotTimeText = "unfinished:", oneShotSizeText = "0.00",
            loopingTimeText = "", loopingSizeText = " 1,2 ")
        val actual = resolveNativeSettingsRestoredDraft(saved, routes, sources)
        assertEquals(saved, actual)
    }

    @Test fun restoredNonpositiveRateUsesTheFreshBaselineRate() {
        val saved = SettingsUiDraft.normalized(base.copy(sampleRate = 0))
        val actual = resolveNativeSettingsRestoredDraft(saved, routes, sources, fallbackRate = 32_000)
        assertEquals(32_000, actual.snapshot.sampleRate)
        assertEquals(32_000, NativeSettingsAudioOptions(actual.snapshot.sampleRate, routes, sources = sources).rates.first())
    }

    @Test fun positiveCustomRateRemainsAnExactOption() {
        val actual = resolveNativeSettingsRestoredDraft(
            SettingsUiDraft.normalized(base.copy(sampleRate = 12_345)), routes, sources)
        assertEquals(12_345, actual.snapshot.sampleRate)
        val options = NativeSettingsAudioOptions(actual.snapshot.sampleRate, routes, sources = sources)
        assertEquals(12_345, options.rates.first())
        assertEquals(1, options.rates.count { it == 12_345 })
    }

    @Test fun restoredRouteKeepsTheReleasedUnconditionalRouteWhileSourceIsResolved() {
        val saved = SettingsUiDraft.normalized(base.copy(
            route = InputRouteMode.BUILTIN_MIC, source = AudioSourceMode.VOICE_CALL))
        val actual = resolveNativeSettingsRestoredDraft(saved, routes, sources)
        assertEquals(InputRouteMode.BUILTIN_MIC, actual.snapshot.route)
        assertEquals(AudioSourceMode.MIC, actual.snapshot.source)
    }

    @Test fun offeredModesUsePublicStableCodesAndPreserveDefaultZero() {
        for (sdk in listOf(28, 29, 37)) {
            val expected = listOf(AudioSourceMode.VOICE_RECOGNITION, AudioSourceMode.VOICE_COMMUNICATION,
                AudioSourceMode.VOICE_PERFORMANCE, AudioSourceMode.CAMCORDER, AudioSourceMode.DEFAULT,
                AudioSourceMode.MIC, AudioSourceMode.UNPROCESSED)
                .filter { sdk >= 29 || it != AudioSourceMode.VOICE_PERFORMANCE }
            var word = LibraryRouter.route(0x5354000f, sdk)
            for (entry in expected) {
                assertEquals(entry.sourceValue, (word and 15) - 1)
                word = word ushr 4
            }
            assertEquals(0, word)
        }
        assertEquals(0x01, LibraryRouter.route(0x53540010, 0))
        assertEquals(0x21, LibraryRouter.route(0x53540010, 1))
    }

    @Test fun durableAndDraftInputsKeepReleasedRouteAndSourceRulesOnDeviceChanges() {
        for (available in listOf(routes, InputRouteMode.entries, listOf(InputRouteMode.BUILTIN_MIC))) {
            for (offered in listOf(sources, listOf(AudioSourceMode.DEFAULT, AudioSourceMode.MIC))) {
                val options = NativeSettingsAudioOptions(44100, available, sources = offered)
                for (source in AudioSourceMode.entries + listOf(null)) for (route in InputRouteMode.entries + listOf(null)) {
                    val input = base.copy(source = source, route = route, channelMode = null, format = null, codec = null)
                    val restored = options.resolveAudio(input, false)
                    val expected = input.copy(source = source?.takeIf { it in offered } ?: offered.first(),
                        route = route ?: InputRouteMode.AUTO, channelMode = ChannelMode.MONO, format = ExportFormat.WAV,
                        sampleRate = 44100, codec = ExportCodec.PCM_16)
                    assertEquals(expected, restored)
                    if (route != null) {
                        assertEquals(expected.copy(route = route.takeIf { it in available } ?: available.first()),
                            options.resolveAudio(input, true))
                    }
                }
            }
        }
        val raw = base.copy(format = ExportFormat.FLAC, channelMode = ChannelMode.STEREO,
            silenceGate = "1;0;20:-40,20000:-60")
        val draft = NativeSettingsAudioOptions(48000, routes, sources = sources)
            .resolve(SettingsUiDraft.normalized(raw))
        assertEquals(raw.copy(silenceGate = "2;0;20:-40,20000:-60;6.0"), draft.snapshot)
    }

    @Test fun optionsAreReusedOnlyWhileCurrentDeviceChoicesAndOrderingMatch() {
        val a = NativeSettingsAudioOptions(44100, routes, sources = sources)
        assertSame(a, a.forRate(44100, routes, 96000))
        val b = a.forRate(48000, routes)
        assertNotSame(a, b)
        assertEquals(48000, b.rates.first())
        assertSame(sources, b.sources)
        val c = b.forRate(48000, InputRouteMode.entries)
        assertNotSame(b, c)
        assertSame(InputRouteMode.entries, c.routes)
        assertEquals(12345, c.forRate(0, c.routes, 12345).rates.first())
        assertEquals(standardSampleRates(), c.forRate(-1, c.routes, 0).rates)
    }

}
