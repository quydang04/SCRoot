package com.scr01.scroot

import android.content.Intent
import java.io.ByteArrayInputStream
import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RootSafetyPolicyTest {

    @Test
    fun autoRootReceiverAcceptsLockedAndUnlockedBootOnly() {
        assertTrue(AutoRootReceiver.handlesBootAction(Intent.ACTION_LOCKED_BOOT_COMPLETED))
        assertTrue(AutoRootReceiver.handlesBootAction(Intent.ACTION_BOOT_COMPLETED))
        assertFalse(AutoRootReceiver.handlesBootAction(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertFalse(AutoRootReceiver.handlesBootAction(null))
    }

    @Test
    fun bootReceiverDefersOnlyLauncherWorkUntilUserUnlock() {
        assertEquals(
            AutoRootService.ACTION_BOOT_ROOT,
            AutoRootReceiver.serviceActionForBoot(
                Intent.ACTION_LOCKED_BOOT_COMPLETED,
                uiDeferred = false,
                userUnlocked = false
            )
        )
        assertEquals(
            AutoRootService.ACTION_BOOT_UI,
            AutoRootReceiver.serviceActionForBoot(
                Intent.ACTION_BOOT_COMPLETED,
                uiDeferred = true,
                userUnlocked = true
            )
        )
        assertEquals(
            null,
            AutoRootReceiver.serviceActionForBoot(
                Intent.ACTION_BOOT_COMPLETED,
                uiDeferred = true,
                userUnlocked = false
            )
        )
        assertEquals(
            AutoRootService.ACTION_BOOT_ROOT,
            AutoRootReceiver.serviceActionForBoot(
                Intent.ACTION_BOOT_COMPLETED,
                uiDeferred = false,
                userUnlocked = true
            )
        )
    }

    @Test
    fun manualRepairDisablesNativeExploitAttempts() {
        assertEquals(0, manualExploitAttemptLimit(moduleLive = true))
        assertEquals(1, manualExploitAttemptLimit(moduleLive = false))
    }

    @Test
    fun autoRootToggleAndFreshBootPromptRequireSupportedTarget() {
        assertFalse(canToggleAutoRoot(targetSupported = false))
        assertTrue(canToggleAutoRoot(targetSupported = true))

        assertFalse(
            shouldPromptFreshBootWindowExpired(
                targetSupported = false,
                windowExpired = true,
                moduleLoaded = false
            )
        )
        assertTrue(
            shouldPromptFreshBootWindowExpired(
                targetSupported = true,
                windowExpired = true,
                moduleLoaded = false
            )
        )
        assertFalse(
            shouldPromptFreshBootWindowExpired(
                targetSupported = true,
                windowExpired = true,
                moduleLoaded = true
            )
        )
        assertFalse(
            shouldPromptFreshBootWindowExpired(
                targetSupported = true,
                windowExpired = false,
                moduleLoaded = false
            )
        )
    }

    @Test
    fun mainUiKeepsPollingDuringTheServicePreparationWindow() {
        assertTrue(
            pipelineIsActive(
                rootFlowRunning = false,
                autoServiceActive = true
            )
        )
        assertTrue(
            pipelineIsActive(
                rootFlowRunning = true,
                autoServiceActive = false
            )
        )
        assertTrue(
            pipelineIsActive(
                rootFlowRunning = false,
                autoServiceActive = false,
                manualGuardActive = true
            )
        )
        assertFalse(
            pipelineIsActive(
                rootFlowRunning = false,
                autoServiceActive = false
            )
        )
    }

    @Test
    fun rejectedServiceStartCannotStopAnActivePipeline() {
        assertFalse(AutoRootService.shouldStopAfterRejectedStart(currentlyRunning = true))
        assertTrue(AutoRootService.shouldStopAfterRejectedStart(currentlyRunning = false))
        assertFalse(
            ManualFlowGuardService.shouldStopAfterRejectedStart(currentlyActive = true)
        )
        assertTrue(
            ManualFlowGuardService.shouldStopAfterRejectedStart(currentlyActive = false)
        )
    }

    @Test
    fun deferredUiShutdownDoesNotRewriteTheCompletedRootAttempt() {
        assertTrue(
            AutoRootService.shouldFinalizeAutomaticAttempt(
                wasRunning = true,
                action = AutoRootService.ACTION_BOOT_ROOT
            )
        )
        assertFalse(
            AutoRootService.shouldFinalizeAutomaticAttempt(
                wasRunning = true,
                action = AutoRootService.ACTION_BOOT_UI
            )
        )
        assertFalse(
            AutoRootService.shouldFinalizeAutomaticAttempt(
                wasRunning = false,
                action = AutoRootService.ACTION_BOOT_ROOT
            )
        )
    }

    @Test
    fun manualPipelineReservationIsExclusiveUntilItsOwnerReleasesIt() {
        ManualFlowGuardService.releasePipelineReservation()
        try {
            assertTrue(ManualFlowGuardService.reservePipeline())
            assertFalse(ManualFlowGuardService.reservePipeline())
            assertTrue(ManualFlowGuardService.isPipelineReservedInProcess())
            assertTrue(ManualFlowGuardService.isActiveInProcess())
        } finally {
            ManualFlowGuardService.releasePipelineReservation()
        }
        assertFalse(ManualFlowGuardService.isPipelineReservedInProcess())
    }

    @Test
    fun automaticServiceLaunchReservationClosesTheOnCreateGap() {
        AutoRootService.releaseLaunchReservation()
        try {
            assertTrue(AutoRootService.reserveLaunch())
            assertFalse(AutoRootService.reserveLaunch())
            assertTrue(AutoRootService.isLaunchReservedInProcess())
            assertTrue(AutoRootService.isActiveInProcess())
        } finally {
            AutoRootService.releaseLaunchReservation()
        }
        assertFalse(AutoRootService.isLaunchReservedInProcess())
    }

    @Test
    fun automaticLogMessagesAreSingleLineBoundedAndControlFree() {
        val value = "line one\nline two\u0000end" + "x".repeat(5_000)
        val bounded = AutoRootService.boundedAutoLogMessage(value)
        assertEquals(4_096, bounded.length)
        assertTrue(bounded.endsWith("…"))
        assertFalse(bounded.any { it.code in 0x00..0x1f || it.code == 0x7f })
    }

    @Test
    fun automaticLogRotationIncludesThePendingEntry() {
        assertFalse(AutoRootService.autoLogNeedsRotation(512L * 1024L - 32L, 32))
        assertTrue(AutoRootService.autoLogNeedsRotation(512L * 1024L - 31L, 32))
        assertTrue(AutoRootService.autoLogNeedsRotation(-1L, 1))
        assertTrue(AutoRootService.autoLogNeedsRotation(0L, -1))
    }

    @Test
    fun pipelineWakeLockCoversTheBoundedRecoveryPath() {
        assertTrue(ROOT_PIPELINE_WAKELOCK_TIMEOUT_MS >= 20L * 60L * 1_000L)
        assertTrue(ROOT_PIPELINE_WAKELOCK_TIMEOUT_MS <= 30L * 60L * 1_000L)
    }

    @Test
    fun procStatStartTimeParsingSurvivesSpacesAndParenthesesInProcessNames() {
        val prefix = "123 (name with ) parenthesis) "
        val fields = mutableListOf("S")
        fields.addAll((4..21).map { it.toString() })
        fields.add("987654")
        fields.addAll(listOf("23", "24"))
        assertEquals(
            987654L,
            RootFlow.processStartTimeFromStat(prefix + fields.joinToString(" "))
        )
        assertEquals(null, RootFlow.processStartTimeFromStat("malformed"))
        assertEquals(
            null,
            RootFlow.processStartTimeFromStat("1 (name) S 1 2 3")
        )
    }

    @Test
    fun traceBusAcceptsEventsOnlyDuringAnActiveRun() {
        assertFalse(BootTraceBus.acceptsPublishedEvents(BootTraceBus.RunState.IDLE))
        assertTrue(BootTraceBus.acceptsPublishedEvents(BootTraceBus.RunState.RUNNING))
        assertFalse(BootTraceBus.acceptsPublishedEvents(BootTraceBus.RunState.SUCCESS))
        assertFalse(BootTraceBus.acceptsPublishedEvents(BootTraceBus.RunState.FAILURE))
    }

    @Test
    fun systemUiReceiptRequiresLiveQuickstepAndBrokerHealth() {
        assertTrue(
            RootFlow.overviewHealthSignalsReady(
                protocol = 1,
                buildId = "scroverview-0.4.8",
                quickstepBound = true,
                brokerReady = true
            )
        )
        assertFalse(
            RootFlow.overviewHealthSignalsReady(
                protocol = 2,
                buildId = "scroverview-0.4.8",
                quickstepBound = true,
                brokerReady = true
            )
        )
        assertFalse(
            RootFlow.overviewHealthSignalsReady(
                protocol = 1,
                buildId = "scroverview-0.4.8",
                quickstepBound = false,
                brokerReady = true
            )
        )
        assertFalse(
            RootFlow.overviewHealthSignalsReady(
                protocol = 1,
                buildId = "scroverview-0.4.8",
                quickstepBound = true,
                brokerReady = false
            )
        )
        assertFalse(
            RootFlow.overviewHealthSignalsReady(
                protocol = 1,
                buildId = "scroverview-0.4.7",
                quickstepBound = true,
                brokerReady = true
            )
        )
    }

    @Test
    fun systemUiReceiptRequiresAnAuthenticatedLiveHomeResponse() {
        val nonce = "01234567-89ab-cdef-0123-456789abcdef"
        assertTrue(
            RootFlow.homeHealthSignalsReady(
                resultCode = 0x5343,
                protocol = 1,
                buildId = "scr01-home-1.7.27",
                expectedNonce = nonce,
                returnedNonce = nonce,
                homeReady = true
            )
        )
        assertFalse(
            RootFlow.homeHealthSignalsReady(
                resultCode = 0x5343,
                protocol = 1,
                buildId = "scr01-home-1.7.27",
                expectedNonce = nonce,
                returnedNonce = "fedcba98-7654-3210-fedc-ba9876543210",
                homeReady = true
            )
        )
        assertFalse(
            RootFlow.homeHealthSignalsReady(
                resultCode = 0,
                protocol = 1,
                buildId = "scr01-home-1.7.27",
                expectedNonce = nonce,
                returnedNonce = nonce,
                homeReady = true
            )
        )
        assertFalse(
            RootFlow.homeHealthSignalsReady(
                resultCode = 0x5343,
                protocol = 2,
                buildId = "scr01-home-1.7.27",
                expectedNonce = nonce,
                returnedNonce = nonce,
                homeReady = true
            )
        )
        assertFalse(
            RootFlow.homeHealthSignalsReady(
                resultCode = 0x5343,
                protocol = 1,
                buildId = "scr01-home-1.7.27",
                expectedNonce = nonce,
                returnedNonce = nonce,
                homeReady = false
            )
        )
        assertFalse(
            RootFlow.homeHealthSignalsReady(
                resultCode = 0x5343,
                protocol = 1,
                buildId = "scr01-home-1.7.26",
                expectedNonce = nonce,
                returnedNonce = nonce,
                homeReady = true
            )
        )
    }

    @Test
    fun sysfsModuleEvidenceWinsWhenProcRowIsHidden() {
        assertTrue(
            RootFlow.moduleStateFromSignals(
                procText = "other_module 4096 0 - Live 0x0\n",
                sysfsVisible = true
            ) == RootFlow.ModuleState.PRESENT
        )
    }

    @Test
    fun unreadableModuleSignalsFailClosed() {
        assertTrue(
            RootFlow.moduleStateFromSignals(
                procText = null,
                sysfsVisible = false
            ) == RootFlow.ModuleState.UNKNOWN
        )
    }

    @Test
    fun unreadableModuleStateStartsOnlyBeforeAnyBootAttempt() {
        assertTrue(
            RootFlow.unknownModuleStateMayStartFresh(
                RootFlow.ModuleState.UNKNOWN,
                exploitRecorded = false
            )
        )
        assertFalse(
            RootFlow.unknownModuleStateMayStartFresh(
                RootFlow.ModuleState.UNKNOWN,
                exploitRecorded = true
            )
        )
        assertFalse(
            RootFlow.unknownModuleStateMayStartFresh(
                RootFlow.ModuleState.ABSENT,
                exploitRecorded = false
            )
        )
        assertFalse(
            RootFlow.unknownModuleStateMayStartFresh(
                RootFlow.ModuleState.PRESENT,
                exploitRecorded = false
            )
        )
    }

    @Test
    fun manualExecutionRequiresTopApp() {
        assertTrue(
            RootFlow.executionClassAllowed(
                RootFlow.ExecutionMode.MANUAL,
                "top-app"
            )
        )
        assertFalse(
            RootFlow.executionClassAllowed(
                RootFlow.ExecutionMode.MANUAL,
                "foreground"
            )
        )
        assertFalse(
            RootFlow.executionClassAllowed(
                RootFlow.ExecutionMode.MANUAL,
                "background"
            )
        )
        assertFalse(
            RootFlow.executionClassAllowed(
                RootFlow.ExecutionMode.MANUAL,
                "unknown"
            )
        )
    }

    @Test
    fun automaticExecutionAllowsOnlyForegroundClasses() {
        assertTrue(
            RootFlow.executionClassAllowed(
                RootFlow.ExecutionMode.AUTO,
                "top-app"
            )
        )
        assertTrue(
            RootFlow.executionClassAllowed(
                RootFlow.ExecutionMode.AUTO,
                "foreground"
            )
        )
        assertFalse(
            RootFlow.executionClassAllowed(
                RootFlow.ExecutionMode.AUTO,
                "background"
            )
        )
        assertFalse(
            RootFlow.executionClassAllowed(
                RootFlow.ExecutionMode.AUTO,
                "unknown"
            )
        )
    }

    @Test
    fun memoryFallbackRequiresFloorHeadroomAndStableTrend() {
        assertTrue(
            RootFlow.fallbackMemorySampleIsQuiet(
                availableKb = 900_000,
                previousAvailableKb = 930_000,
                lowMemory = false,
                thresholdKb = 250_000
            )
        )
        assertFalse(
            RootFlow.fallbackMemorySampleIsQuiet(
                availableKb = 749_999,
                previousAvailableKb = null,
                lowMemory = false,
                thresholdKb = 250_000
            )
        )
        assertFalse(
            RootFlow.fallbackMemorySampleIsQuiet(
                availableKb = 900_000,
                previousAvailableKb = 1_050_000,
                lowMemory = false,
                thresholdKb = 250_000
            )
        )
        assertFalse(
            RootFlow.fallbackMemorySampleIsQuiet(
                availableKb = 900_000,
                previousAvailableKb = 900_000,
                lowMemory = true,
                thresholdKb = 250_000
            )
        )
    }

    @Test
    fun nativeEntryRejectsObservedLowFreeFailureState() {
        assertFalse(
            RootFlow.nativeEntryMemoryIsSafe(
                RootFlow.MemoryState(
                    freeKb = 27_684,
                    availableKb = 1_227_736,
                    cachedKb = 800_000
                )
            )
        )
        assertFalse(
            RootFlow.nativeEntryMemoryIsSafe(
                RootFlow.MemoryState(
                    freeKb = 0,
                    availableKb = 1_200_000,
                    cachedKb = 800_000
                )
            )
        )
    }

    @Test
    fun nativeEntryRequiresBothFreeAndAvailableFloors() {
        assertTrue(
            RootFlow.nativeEntryMemoryIsSafe(
                RootFlow.MemoryState(
                    freeKb = 80_000,
                    availableKb = 750_000,
                    cachedKb = 500_000
                )
            )
        )
        assertFalse(
            RootFlow.nativeEntryMemoryIsSafe(
                RootFlow.MemoryState(
                    freeKb = 250_000,
                    availableKb = 749_999,
                    cachedKb = 300_000
                )
            )
        )
    }

    @Test
    fun moduleParserUsesExactFirstField() {
        assertTrue(
            RootFlow.moduleStateFromProcText(
                "ksu_glue 131072 0 - Live 0x00000000\nother 4096 0 - Live 0x0\n"
            ) == RootFlow.ModuleState.PRESENT
        )
        assertTrue(
            RootFlow.moduleStateFromProcText(
                "ksu_glue_debug 131072 0 - Live 0x00000000\n"
            ) == RootFlow.ModuleState.ABSENT
        )
    }

    @Test
    fun interruptionRequiresRebootOnlyAfterAnUnresolvedExploit() {
        assertTrue(
            AutoRootPreferences.interruptionStatus(
                exploitRecorded = true,
                moduleLoaded = false
            ) == AutoRootPreferences.STATUS_REBOOT_REQUIRED
        )
        assertTrue(
            AutoRootPreferences.interruptionStatus(
                exploitRecorded = false,
                moduleLoaded = false
            ) == AutoRootPreferences.STATUS_SAFE_FAILURE
        )
        assertTrue(
            AutoRootPreferences.interruptionStatus(
                exploitRecorded = true,
                moduleLoaded = true
            ) == AutoRootPreferences.STATUS_SAFE_FAILURE
        )
    }

    @Test
    fun freshBootWindowExpiresOnlyAfterTheExact240SecondBoundary() {
        assertFalse(RootFlow.exploitWindowExpired(239.999))
        assertFalse(RootFlow.exploitWindowExpired(240.0))
        assertTrue(RootFlow.exploitWindowExpired(240.001))
        assertTrue(RootFlow.exploitWindowExpired(Double.NaN))
        assertTrue(RootFlow.exploitWindowExpired(-1.0))
    }

    @Test
    fun staleAutomaticRunningStateIsOnlyOrphanedWithoutALivePipeline() {
        assertTrue(
            AutoRootPreferences.automaticAttemptIsOrphaned(
                AutoRootPreferences.STATUS_RUNNING,
                pipelineActive = false
            )
        )
        assertFalse(
            AutoRootPreferences.automaticAttemptIsOrphaned(
                AutoRootPreferences.STATUS_RUNNING,
                pipelineActive = true
            )
        )
        assertFalse(
            AutoRootPreferences.automaticAttemptIsOrphaned(
                AutoRootPreferences.STATUS_SUCCESS,
                pipelineActive = false
            )
        )
        assertFalse(
            AutoRootPreferences.automaticAttemptIsOrphaned(
                null,
                pipelineActive = false
            )
        )
    }

    @Test
    fun persistedDetailsAndReceiptCountersStayBounded() {
        val oversized = "x".repeat(10_000)
        val bounded = AutoRootPreferences.boundedDetail(oversized)
        assertEquals(512, bounded.length)
        assertTrue(bounded.endsWith("…"))
        assertEquals(
            "line one line two end",
            AutoRootPreferences.boundedDetail("line one\nline two\u0000end")
        )
        assertEquals(1, AutoRootPreferences.incrementReceiptCount(-7))
        assertEquals(1, AutoRootPreferences.incrementReceiptCount(0))
        assertEquals(42, AutoRootPreferences.incrementReceiptCount(41))
        assertEquals(
            Int.MAX_VALUE,
            AutoRootPreferences.incrementReceiptCount(Int.MAX_VALUE)
        )
    }

    @Test
    fun bootIdMustUseTheCanonicalKernelUuidShape() {
        assertTrue(
            AutoRootPreferences.validBootId("01234567-89ab-cdef-0123-456789abcdef")
        )
        assertTrue(
            AutoRootPreferences.validBootId("01234567-89AB-CDEF-0123-456789ABCDEF")
        )
        assertFalse(AutoRootPreferences.validBootId("0123456789abcdef0123456789abcdef"))
        assertFalse(AutoRootPreferences.validBootId("--------"))
        assertFalse(
            AutoRootPreferences.validBootId("01234567-89ab-cdef-0123-456789abcdef-extra")
        )
    }

    @Test
    fun corruptedPersistedStatusesFailClosed() {
        assertEquals(
            AutoRootPreferences.STATUS_SAFE_FAILURE,
            AutoRootPreferences.normalizedAttemptStatus("corrupt")
        )
        assertEquals(
            AutoRootPreferences.STATUS_REBOOT_REQUIRED,
            AutoRootPreferences.normalizedExploitStatus("corrupt")
        )
        assertEquals(
            AutoRootPreferences.STATUS_RUNNING,
            AutoRootPreferences.normalizedAttemptStatus(
                AutoRootPreferences.STATUS_RUNNING
            )
        )
        assertEquals(null, AutoRootPreferences.normalizedAttemptStatus(null))
    }

    @Test
    fun automaticAttemptTerminalStateCannotBeOverwritten() {
        val terminalStates = listOf(
            AutoRootPreferences.STATUS_SUCCESS,
            AutoRootPreferences.STATUS_SAFE_FAILURE,
            AutoRootPreferences.STATUS_REBOOT_REQUIRED
        )
        terminalStates.forEach { requested ->
            assertTrue(
                AutoRootPreferences.automaticFinishAllowed(
                    AutoRootPreferences.STATUS_RUNNING,
                    requested
                )
            )
            terminalStates.forEach { current ->
                assertFalse(
                    AutoRootPreferences.automaticFinishAllowed(current, requested)
                )
            }
        }
        assertFalse(
            AutoRootPreferences.automaticFinishAllowed(
                AutoRootPreferences.STATUS_RUNNING,
                AutoRootPreferences.STATUS_RUNNING
            )
        )
        assertFalse(AutoRootPreferences.automaticFinishAllowed(null, "corrupt"))
    }

    @Test
    fun nativeAttemptTerminalStateCannotBeOverwritten() {
        listOf(
            AutoRootPreferences.STATUS_SUCCESS,
            AutoRootPreferences.STATUS_REBOOT_REQUIRED
        ).forEach { requested ->
            assertTrue(
                AutoRootPreferences.exploitFinishAllowed(
                    AutoRootPreferences.STATUS_RUNNING,
                    requested
                )
            )
            assertFalse(
                AutoRootPreferences.exploitFinishAllowed(
                    AutoRootPreferences.STATUS_SUCCESS,
                    requested
                )
            )
            assertFalse(
                AutoRootPreferences.exploitFinishAllowed(
                    AutoRootPreferences.STATUS_REBOOT_REQUIRED,
                    requested
                )
            )
        }
        assertFalse(
            AutoRootPreferences.exploitFinishAllowed(
                AutoRootPreferences.STATUS_RUNNING,
                AutoRootPreferences.STATUS_SAFE_FAILURE
            )
        )
        assertFalse(AutoRootPreferences.exploitFinishAllowed(null, "corrupt"))
    }

    @Test
    fun processOutputReaderBoundsAnIndividualLineWhileContinuingToDrain() {
        val captured = mutableListOf<String>()
        val payload = ("x".repeat(100_000) + "\r\nnext").toByteArray()
        RootFlow.consumeBoundedProcessOutput(ByteArrayInputStream(payload), captured::add)
        assertEquals(2, captured.size)
        assertEquals(16 * 1024, captured[0].length)
        assertTrue(captured[0].endsWith("…"))
        assertEquals("next", captured[1])
    }

    @Test
    fun privilegedShellWrapperQuotesEveryByteAsLiteralText() {
        assertEquals("''", RootFlow.shellSingleQuote(""))
        assertEquals(
            "'alpha'\"'\"' beta\n\$(id)'",
            RootFlow.shellSingleQuote("alpha' beta\n\$(id)")
        )
    }

    @Test
    fun stagedUiCleanupKeepsOnlyCurrentSignedAssets() {
        assertFalse(
            RootFlow.shouldPruneStagedUiFile("scr01-home-ui-1.7.29.zip")
        )
        assertFalse(
            RootFlow.shouldPruneStagedUiFile("scr01-overview-bridge-0.4.38.zip")
        )
        assertTrue(
            RootFlow.shouldPruneStagedUiFile("scr01-home-ui-1.7.12.zip")
        )
        assertTrue(
            RootFlow.shouldPruneStagedUiFile("scr01-overview-bridge-0.4.38.zip.new")
        )
        assertFalse(RootFlow.shouldPruneStagedUiFile("manager.apk"))
        assertFalse(RootFlow.shouldPruneStagedUiFile("scr01-home-ui.zip"))
    }

    @Test
    fun systemUiReceiptPinsExactArchiveContents() {
        val receipt = RootFlow.expectedSystemUiReceipt(
            "01234567-89ab-cdef-0123-456789abcdef"
        )
        assertEquals("format=2", receipt.first())
        assertTrue(receipt.contains("scr01_scroot_menu=1.7.29"))
        assertTrue(receipt.contains("scr01_overview_bridge=0.4.38"))
        assertTrue(receipt.any { it.matches(Regex("home_archive=[0-9a-f]{64}")) })
        assertTrue(receipt.any { it.matches(Regex("overview_archive=[0-9a-f]{64}")) })
        assertEquals(receipt.size, receipt.toSet().size)
    }

    @Test
    fun systemUiLiveHealthRequiresBothComponents() {
        assertTrue(RootFlow.SystemUiLiveHealth(true, true).ready)
        assertFalse(RootFlow.SystemUiLiveHealth(true, false).ready)
        assertFalse(RootFlow.SystemUiLiveHealth(false, true).ready)
        assertFalse(RootFlow.SystemUiLiveHealth(false, false).ready)
    }

    @Test
    fun missingSystemUiReceiptRecoversOnlyFromCompleteLiveHealth() {
        assertTrue(RootFlow.systemUiReceiptCanRecover(false, true))
        assertFalse(RootFlow.systemUiReceiptCanRecover(false, false))
        assertFalse(RootFlow.systemUiReceiptCanRecover(true, true))
        assertFalse(RootFlow.systemUiReceiptCanRecover(true, false))
    }

    @Test
    fun uiRecoveryIsLimitedToComponentActivationFailures() {
        assertTrue(RootFlow.provisionFailureMayUseLiveRecovery(57, false))
        assertTrue(RootFlow.provisionFailureMayUseLiveRecovery(58, false))
        assertTrue(RootFlow.provisionFailureMayUseLiveRecovery(59, false))
        assertFalse(RootFlow.provisionFailureMayUseLiveRecovery(56, false))
        assertFalse(RootFlow.provisionFailureMayUseLiveRecovery(60, false))
        assertFalse(RootFlow.provisionFailureMayUseLiveRecovery(58, true))
    }

    @Test
    fun privateArtifactChecksRejectSymlinksAndDirectories() {
        val directory = Files.createTempDirectory("scroot-artifact-test").toFile()
        val regular = directory.resolve("payload.zip")
        regular.writeText("payload")
        val symlink = directory.resolve("payload-link.zip")
        Files.createSymbolicLink(symlink.toPath(), regular.toPath())

        assertTrue(RootFlow.isRegularFileNoFollow(regular))
        assertFalse(RootFlow.isRegularFileNoFollow(symlink))
        assertFalse(RootFlow.isRegularFileNoFollow(directory))

        symlink.delete()
        regular.delete()
        directory.delete()
    }

    @Test
    fun exactPackageValidationRejectsSplitApks() {
        assertTrue(RootFlow.hasNoSplitApks(null))
        assertTrue(RootFlow.hasNoSplitApks(emptyArray()))
        assertFalse(RootFlow.hasNoSplitApks(arrayOf("/data/app/example/split_config.apk")))
    }

    @Test
    fun nativeTerminalReceiptRequiresExactlyOneKnownOutcome() {
        val receipt = RootFlow.parseNativeResult(
            listOf(
                "[pressure] step=40 free=90000KiB available=800000KiB",
                "[result] PGD_AMBIGUOUS phase=post-uaf detail=reboot_required"
            )
        )
        assertEquals(RootFlow.NativeOutcome.PGD_AMBIGUOUS, receipt?.outcome)
        assertEquals("post-uaf", receipt?.phase)
        assertEquals("reboot_required", receipt?.detail)

        assertEquals(null, RootFlow.parseNativeResult(emptyList()))
        assertEquals(
            null,
            RootFlow.parseNativeResult(
                listOf(
                    "[result] SAFE_ABORT phase=preflight detail=target_or_resource_gate",
                    "[result] SAFE_ABORT phase=preflight detail=target_or_resource_gate"
                )
            )
        )
        assertEquals(
            null,
            RootFlow.parseNativeResult(
                listOf("[result] UNKNOWN phase=preflight detail=invalid")
            )
        )
    }

    @Test
    fun nativeTerminalReceiptMustMatchExitAndCannotBeTimedOut() {
        val receipt = RootFlow.parseNativeResult(
            listOf("[result] PATCH_DIRTY phase=verify detail=root_not_observed")
        )
        assertTrue(RootFlow.nativeResultProtocolValid(receipt, 25, false))
        assertFalse(RootFlow.nativeResultProtocolValid(receipt, 0, false))
        assertFalse(RootFlow.nativeResultProtocolValid(receipt, 25, true))
        assertFalse(RootFlow.nativeResultProtocolValid(null, 25, false))
        assertTrue(receipt?.outcome?.postUaf == true)
        assertTrue(receipt?.outcome?.allowsHookProbe == true)

        val safeAbort = RootFlow.parseNativeResult(
            listOf("[result] SAFE_ABORT phase=preflight detail=target_or_resource_gate")
        )
        assertFalse(safeAbort?.outcome?.postUaf == true)
        assertFalse(safeAbort?.outcome?.allowsHookProbe == true)
    }

    @Test
    fun bootIntegrityGateRequiresTheExactLockedGreenVbmetaProfile() {
        val exact = mapOf(
            "ro.boot.verifiedbootstate" to "green",
            "ro.boot.flash.locked" to "1",
            "ro.boot.vbmeta.device_state" to "locked",
            "ro.boot.vbmeta.digest" to
                "0ab23dc077c30cf74af348898ce4e04473773db0257d1ed85ca3e5a4c35d0c49",
            "ro.boot.vbmeta.hash_alg" to "sha256",
            "ro.boot.veritymode" to "enforcing"
        )
        assertEquals(null, RootFlow.bootIntegrityMismatch(exact))
        assertEquals(
            "verified boot state",
            RootFlow.bootIntegrityMismatch(
                exact + ("ro.boot.verifiedbootstate" to "orange")
            )
        )
        assertEquals(
            "bootloader lock",
            RootFlow.bootIntegrityMismatch(exact + ("ro.boot.flash.locked" to "0"))
        )
        assertEquals(
            "vbmeta digest",
            RootFlow.bootIntegrityMismatch(exact + ("ro.boot.vbmeta.digest" to "deadbeef"))
        )
        assertEquals(
            "verity mode",
            RootFlow.bootIntegrityMismatch(exact - "ro.boot.veritymode")
        )
    }

    @Test
    fun fallbackMemoryHeadroomViolationsReportsExactSafetyFloors() {
        assertEquals(
            emptyList<String>(),
            RootFlow.fallbackMemoryHeadroomViolations(
                availableKb = 900_000,
                freeKb = 100_000,
                lowMemory = false,
                thresholdKb = 250_000,
                minimumFreeKb = 80_000
            )
        )
        assertEquals(
            listOf(
                "available<750000KiB",
                "available<threshold+262144KiB",
                "lowMemory=true",
                "free<80000KiB"
            ),
            RootFlow.fallbackMemoryHeadroomViolations(
                availableKb = 500_000,
                freeKb = 40_000,
                lowMemory = true,
                thresholdKb = 300_000,
                minimumFreeKb = 80_000
            )
        )
        assertEquals(
            listOf("available<threshold+262144KiB"),
            RootFlow.fallbackMemoryHeadroomViolations(
                availableKb = 800_000,
                freeKb = 10_000,
                lowMemory = false,
                thresholdKb = 600_000,
                minimumFreeKb = 0
            )
        )
    }

    @Test
    fun evaluateFallbackMemorySamplesRecoversAfterTransientSpike() {
        val logged = mutableListOf<Triple<Int, Int, List<String>>>()
        val result = RootFlow.evaluateFallbackMemorySamples(
            samples = sequenceOf(
                RootFlow.FallbackSample(
                    availableKb = 600_000,
                    freeKb = 120_000,
                    lowMemory = false,
                    thresholdKb = 250_000
                ),
                RootFlow.FallbackSample(
                    availableKb = 950_000,
                    freeKb = 120_000,
                    lowMemory = false,
                    thresholdKb = 250_000
                ),
                RootFlow.FallbackSample(
                    availableKb = 940_000,
                    freeKb = 120_000,
                    lowMemory = false,
                    thresholdKb = 250_000
                ),
                RootFlow.FallbackSample(
                    availableKb = 935_000,
                    freeKb = 115_000,
                    lowMemory = false,
                    thresholdKb = 250_000
                ),
                RootFlow.FallbackSample(
                    availableKb = 930_000,
                    freeKb = 112_000,
                    lowMemory = false,
                    thresholdKb = 250_000
                )
            ),
            minimumFreeKb = 80_000
        ) { window, _, consecutiveQuiet, violations ->
            logged.add(Triple(window, consecutiveQuiet, violations))
        }
        assertTrue(result.passed)
        assertEquals(emptyList<String>(), result.lastViolations)
        assertEquals(
            listOf(
                Triple(1, 0, listOf("available<750000KiB")),
                Triple(2, 1, emptyList()),
                Triple(3, 2, emptyList()),
                Triple(4, 3, emptyList()),
                Triple(5, 4, emptyList())
            ),
            logged
        )
    }

    @Test
    fun memoryFallbackRejectsSharpFreeMemoryDrop() {
        assertTrue(
            RootFlow.fallbackMemorySampleIsQuiet(
                availableKb = 900_000,
                previousAvailableKb = 900_000,
                lowMemory = false,
                thresholdKb = 250_000,
                freeKb = 139_712,
                previousFreeKb = 152_000
            )
        )
        assertFalse(
            RootFlow.fallbackMemorySampleIsQuiet(
                availableKb = 900_000,
                previousAvailableKb = 900_000,
                lowMemory = false,
                thresholdKb = 250_000,
                freeKb = 139_711,
                previousFreeKb = 152_000
            )
        )
    }

    @Test
    fun postPreconditionFloorRequires220MiBFreeAnd750MiBAvailable() {
        assertTrue(
            RootFlow.postPreconditionMemoryIsSafe(
                RootFlow.MemoryState(
                    freeKb = 220_000,
                    availableKb = 750_000,
                    cachedKb = 500_000
                )
            )
        )
        assertFalse(
            RootFlow.postPreconditionMemoryIsSafe(
                RootFlow.MemoryState(
                    freeKb = 219_999,
                    availableKb = 950_000,
                    cachedKb = 500_000
                )
            )
        )
        assertFalse(
            RootFlow.postPreconditionMemoryIsSafe(
                RootFlow.MemoryState(
                    freeKb = 260_000,
                    availableKb = 749_999,
                    cachedKb = 500_000
                )
            )
        )
    }

    @Test
    fun settleMemoryStableRejectsDropDuringPreLaunchSettle() {
        val before = RootFlow.MemoryState(
            freeKb = 260_000,
            availableKb = 1_000_000,
            cachedKb = 800_000
        )
        assertTrue(
            RootFlow.settleMemoryStable(
                before = before,
                after = before.copy(freeKb = 247_712, availableKb = 967_232),
                requirePostPrepFloor = true
            )
        )
        assertFalse(
            RootFlow.settleMemoryStable(
                before = before,
                after = before.copy(freeKb = 247_711),
                requirePostPrepFloor = true
            )
        )
        assertFalse(
            RootFlow.settleMemoryStable(
                before = before,
                after = before.copy(availableKb = 967_231),
                requirePostPrepFloor = true
            )
        )
        assertFalse(
            RootFlow.settleMemoryStable(
                before = RootFlow.MemoryState(224_000, 900_000, 600_000),
                after = RootFlow.MemoryState(219_000, 895_000, 600_000),
                requirePostPrepFloor = true
            )
        )
        assertTrue(
            RootFlow.settleMemoryStable(
                before = RootFlow.MemoryState(224_000, 900_000, 600_000),
                after = RootFlow.MemoryState(219_000, 895_000, 600_000),
                requirePostPrepFloor = false
            )
        )
    }

    @Test
    fun traceBusUiFreezeNotifiesListenersAndResetsOnBeginAndComplete() {
        val events = mutableListOf<Boolean>()
        val listener = object : BootTraceBus.Listener {
            override fun onTraceReset(snapshot: BootTraceBus.Snapshot) {}
            override fun onTraceLine(line: BootTraceBus.Line) {}
            override fun onTraceFinished(state: BootTraceBus.RunState, detail: String) {}
            override fun onUiFreezeChanged(frozen: Boolean) {
                events.add(frozen)
            }
        }
        val originalClock = BootTraceBus.elapsedClock
        BootTraceBus.elapsedClock = { 1_000L }
        val snapshot = BootTraceBus.register(listener)
        try {
            assertFalse(snapshot.uiFrozen)
            BootTraceBus.setUiFrozen(true)
            assertTrue(BootTraceBus.isUiFrozen())
            BootTraceBus.begin()
            assertFalse(BootTraceBus.isUiFrozen())
            BootTraceBus.setUiFrozen(true)
            BootTraceBus.setUiFrozen(true)
            assertTrue(BootTraceBus.isUiFrozen())
            BootTraceBus.setUiFrozen(false)
            assertFalse(BootTraceBus.isUiFrozen())
            assertEquals(listOf(true, true, false), events)
            BootTraceBus.setUiFrozen(true)
            BootTraceBus.complete(success = true, completionDetail = "done")
            assertFalse(BootTraceBus.isUiFrozen())
        } finally {
            BootTraceBus.setUiFrozen(false)
            BootTraceBus.unregister(listener)
            BootTraceBus.elapsedClock = originalClock
        }
    }

    @Test
    fun postPanicGuardBlocksWarmRebootAfterPanicOrInterruptedSetup() {
        assertEquals(null, RootFlow.evaluatePostPanicGuard("reboot", false))
        assertEquals(null, RootFlow.evaluatePostPanicGuard("power_key", false))
        assertEquals(null, RootFlow.evaluatePostPanicGuard("power_key", true))
        assertEquals(null, RootFlow.evaluatePostPanicGuard("charger", true))
        assertEquals(null, RootFlow.evaluatePostPanicGuard("cold", true))
        assertTrue(RootFlow.evaluatePostPanicGuard("kernel_panic", false) != null)
        assertTrue(RootFlow.evaluatePostPanicGuard("watchdog_reset", false) != null)
        assertTrue(RootFlow.evaluatePostPanicGuard("reboot", true) != null)
        assertTrue(RootFlow.evaluatePostPanicGuard("", true) != null)
        assertEquals(
            AutoRootService.Companion.AutomaticOutcomeKind.POST_PANIC_STOPPED,
            AutoRootService.classifyAutomaticOutcome(
                RootFlow.Result(
                    rooted = false,
                    moduleLoaded = false,
                    managerCrowned = false,
                    userspaceReady = false,
                    exploitAttempted = false,
                    postPanicBlocked = true
                )
            )
        )
    }

    @Test
    fun preLaunchSettleRetryAllowedWithinBudgetAndSafeFloor() {
        val safeMem = RootFlow.MemoryState(
            freeKb = 258_000,
            availableKb = 1_024_000,
            cachedKb = 900_000
        )
        val lowMem = RootFlow.MemoryState(
            freeKb = 70_000,
            availableKb = 1_024_000,
            cachedKb = 900_000
        )
        assertTrue(RootFlow.canRetryPreLaunchSettle(0, 2, 113.0, safeMem))
        assertTrue(RootFlow.canRetryPreLaunchSettle(1, 2, 180.0, safeMem))
        assertFalse(RootFlow.canRetryPreLaunchSettle(2, 2, 113.0, safeMem))
        assertFalse(RootFlow.canRetryPreLaunchSettle(0, 2, 229.0, safeMem))
        assertFalse(RootFlow.canRetryPreLaunchSettle(0, 2, 113.0, lowMem))
    }

    @Test
    fun durablePendingMarkerTriggersPostPanicGuardEvenIfPrefsCommitWasLost() {
        val currentBoot = "11111111-1111-1111-1111-111111111111"
        val prevBoot = "22222222-2222-2222-2222-222222222222"
        val olderBoot = "33333333-3333-3333-3333-333333333333"
        assertTrue(
            AutoRootPreferences.isPreviousBootInterrupted(
                currentBootId = currentBoot,
                prefsBootId = olderBoot,
                prefsStatus = AutoRootPreferences.STATUS_SUCCESS,
                markerBootId = prevBoot
            )
        )
        assertTrue(
            AutoRootPreferences.isPreviousBootInterrupted(
                currentBootId = currentBoot,
                prefsBootId = prevBoot,
                prefsStatus = AutoRootPreferences.STATUS_RUNNING,
                markerBootId = null
            )
        )
        assertFalse(
            AutoRootPreferences.isPreviousBootInterrupted(
                currentBootId = currentBoot,
                prefsBootId = prevBoot,
                prefsStatus = AutoRootPreferences.STATUS_SUCCESS,
                markerBootId = null
            )
        )
        assertFalse(
            AutoRootPreferences.isPreviousBootInterrupted(
                currentBootId = currentBoot,
                prefsBootId = olderBoot,
                prefsStatus = AutoRootPreferences.STATUS_SUCCESS,
                markerBootId = currentBoot
            )
        )
    }

    @Test
    fun evaluateFallbackMemorySamplesFailsSafelyWhenHeadroomStaysLow() {
        val lowAvailable = RootFlow.evaluateFallbackMemorySamples(
            samples = sequenceOf(
                RootFlow.FallbackSample(
                    availableKb = 700_000,
                    freeKb = 100_000,
                    lowMemory = false,
                    thresholdKb = 250_000
                ),
                RootFlow.FallbackSample(
                    availableKb = 720_000,
                    freeKb = 100_000,
                    lowMemory = false,
                    thresholdKb = 250_000
                )
            )
        )
        assertFalse(lowAvailable.passed)
        assertEquals(listOf("available<750000KiB"), lowAvailable.lastViolations)

        val lowFree = RootFlow.evaluateFallbackMemorySamples(
            samples = sequenceOf(
                RootFlow.FallbackSample(
                    availableKb = 950_000,
                    freeKb = 50_000,
                    lowMemory = false,
                    thresholdKb = 250_000
                ),
                RootFlow.FallbackSample(
                    availableKb = 950_000,
                    freeKb = 50_000,
                    lowMemory = false,
                    thresholdKb = 250_000
                )
            ),
            minimumFreeKb = 80_000
        )
        assertFalse(lowFree.passed)
        assertEquals(listOf("free<80000KiB"), lowFree.lastViolations)

        val lowMemoryFlag = RootFlow.evaluateFallbackMemorySamples(
            samples = sequenceOf(
                RootFlow.FallbackSample(
                    availableKb = 950_000,
                    freeKb = 120_000,
                    lowMemory = true,
                    thresholdKb = 250_000
                ),
                RootFlow.FallbackSample(
                    availableKb = 950_000,
                    freeKb = 120_000,
                    lowMemory = true,
                    thresholdKb = 250_000
                )
            )
        )
        assertFalse(lowMemoryFlag.passed)
        assertEquals(listOf("lowMemory=true"), lowMemoryFlag.lastViolations)
    }

    @Test
    fun automaticOutcomeClassifiesMemorySafetyAndPreflightStopsSeparately() {
        assertEquals(
            AutoRootService.Companion.AutomaticOutcomeKind.MEMORY_SAFETY_STOPPED,
            AutoRootService.classifyAutomaticOutcome(
                RootFlow.Result(
                    rooted = false,
                    moduleLoaded = false,
                    managerCrowned = false,
                    userspaceReady = false,
                    exploitAttempted = false,
                    memorySafetyBlocked = true
                )
            )
        )
        assertEquals(
            AutoRootService.Companion.AutomaticOutcomeKind.PREFLIGHT_STOPPED,
            AutoRootService.classifyAutomaticOutcome(
                RootFlow.Result(
                    rooted = false,
                    moduleLoaded = false,
                    managerCrowned = false,
                    userspaceReady = false,
                    exploitAttempted = false,
                    memorySafetyBlocked = false
                )
            )
        )
        assertEquals(
            AutoRootService.Companion.AutomaticOutcomeKind.USERSPACE_ATTENTION,
            AutoRootService.classifyAutomaticOutcome(
                RootFlow.Result(
                    rooted = true,
                    moduleLoaded = true,
                    managerCrowned = false,
                    userspaceReady = false,
                    exploitAttempted = true
                )
            )
        )
        assertEquals(
            AutoRootService.Companion.AutomaticOutcomeKind.EXPLOIT_FAILED_REBOOT,
            AutoRootService.classifyAutomaticOutcome(
                RootFlow.Result(
                    rooted = false,
                    moduleLoaded = false,
                    managerCrowned = false,
                    userspaceReady = false,
                    exploitAttempted = true
                )
            )
        )
    }

    @Test
    fun earlyBootQuietDeadlineGivesAutoExtraHeadroomWhileCappingAt240s() {
        assertEquals(
            180.0,
            RootFlow.earlyBootQuietDeadline(RootFlow.ExecutionMode.AUTO, 30.0),
            0.001
        )
        assertEquals(
            195.0,
            RootFlow.earlyBootQuietDeadline(RootFlow.ExecutionMode.AUTO, 165.0),
            0.001
        )
        assertEquals(
            240.0,
            RootFlow.earlyBootQuietDeadline(RootFlow.ExecutionMode.AUTO, 225.0),
            0.001
        )
        assertEquals(
            140.0,
            RootFlow.earlyBootQuietDeadline(RootFlow.ExecutionMode.MANUAL, 30.0),
            0.001
        )
        assertEquals(
            160.0,
            RootFlow.earlyBootQuietDeadline(RootFlow.ExecutionMode.MANUAL, 130.0),
            0.001
        )
        assertEquals(
            240.0,
            RootFlow.earlyBootQuietDeadline(RootFlow.ExecutionMode.MANUAL, 230.0),
            0.001
        )
    }

    @Test
    fun autoModeWaitsBrieflyForForegroundExecutionClassOnly() {
        assertTrue(
            RootFlow.shouldWaitForExecutionClass(
                RootFlow.ExecutionMode.AUTO,
                "background",
                0L
            )
        )
        assertTrue(
            RootFlow.shouldWaitForExecutionClass(
                RootFlow.ExecutionMode.AUTO,
                "unknown",
                9_999L
            )
        )
        assertFalse(
            RootFlow.shouldWaitForExecutionClass(
                RootFlow.ExecutionMode.AUTO,
                "background",
                10_000L
            )
        )
        assertFalse(
            RootFlow.shouldWaitForExecutionClass(
                RootFlow.ExecutionMode.AUTO,
                "foreground",
                0L
            )
        )
        assertFalse(
            RootFlow.shouldWaitForExecutionClass(
                RootFlow.ExecutionMode.AUTO,
                "top-app",
                0L
            )
        )
        assertFalse(
            RootFlow.shouldWaitForExecutionClass(
                RootFlow.ExecutionMode.MANUAL,
                "background",
                0L
            )
        )
    }

    @Test
    fun safeFailureRetryIsAllowedOnceOnlyBeforeAnyExploitOrWindowExpiry() {
        assertTrue(
            AutoRootPreferences.canRetrySafeFailureForCurrentBoot(
                attemptStatus = AutoRootPreferences.STATUS_SAFE_FAILURE,
                exploitRecorded = false,
                moduleLoaded = false,
                retryCount = 0,
                windowExpired = false
            )
        )
        assertFalse(
            AutoRootPreferences.canRetrySafeFailureForCurrentBoot(
                attemptStatus = AutoRootPreferences.STATUS_SAFE_FAILURE,
                exploitRecorded = true,
                moduleLoaded = false,
                retryCount = 0,
                windowExpired = false
            )
        )
        assertFalse(
            AutoRootPreferences.canRetrySafeFailureForCurrentBoot(
                attemptStatus = AutoRootPreferences.STATUS_SAFE_FAILURE,
                exploitRecorded = false,
                moduleLoaded = true,
                retryCount = 0,
                windowExpired = false
            )
        )
        assertFalse(
            AutoRootPreferences.canRetrySafeFailureForCurrentBoot(
                attemptStatus = AutoRootPreferences.STATUS_SAFE_FAILURE,
                exploitRecorded = false,
                moduleLoaded = false,
                retryCount = AutoRootPreferences.MAX_SAFE_BOOT_RETRIES,
                windowExpired = false
            )
        )
        assertFalse(
            AutoRootPreferences.canRetrySafeFailureForCurrentBoot(
                attemptStatus = AutoRootPreferences.STATUS_SAFE_FAILURE,
                exploitRecorded = false,
                moduleLoaded = false,
                retryCount = 0,
                windowExpired = true
            )
        )
        assertFalse(
            AutoRootPreferences.canRetrySafeFailureForCurrentBoot(
                attemptStatus = AutoRootPreferences.STATUS_REBOOT_REQUIRED,
                exploitRecorded = false,
                moduleLoaded = false,
                retryCount = 0,
                windowExpired = false
            )
        )
        assertFalse(
            AutoRootPreferences.canRetrySafeFailureForCurrentBoot(
                attemptStatus = AutoRootPreferences.STATUS_SUCCESS,
                exploitRecorded = false,
                moduleLoaded = false,
                retryCount = 0,
                windowExpired = false
            )
        )
        assertFalse(
            AutoRootPreferences.canRetrySafeFailureForCurrentBoot(
                attemptStatus = AutoRootPreferences.STATUS_RUNNING,
                exploitRecorded = false,
                moduleLoaded = false,
                retryCount = 0,
                windowExpired = false
            )
        )
    }

    @Test
    fun deferredUiRepairRetriesOnceOnlyWhenIncompleteAndNotDestroying() {
        assertTrue(
            AutoRootService.shouldRetryDeferredUiRepair(
                attempt = 1,
                complete = false,
                destroying = false
            )
        )
        assertFalse(
            AutoRootService.shouldRetryDeferredUiRepair(
                attempt = 1,
                complete = true,
                destroying = false
            )
        )
        assertFalse(
            AutoRootService.shouldRetryDeferredUiRepair(
                attempt = 1,
                complete = false,
                destroying = true
            )
        )
        assertFalse(
            AutoRootService.shouldRetryDeferredUiRepair(
                attempt = AutoRootService.DEFERRED_UI_MAX_ATTEMPTS,
                complete = false,
                destroying = false
            )
        )
        assertFalse(
            AutoRootService.shouldRetryDeferredUiRepair(
                attempt = 0,
                complete = false,
                destroying = false
            )
        )
    }

    @Test
    fun untrustedHealthCallerDetectionMatchesOnlyTheSignerRejection() {
        assertTrue(
            RootFlow.isUntrustedHealthCallerError(
                SecurityException("Untrusted SCRoot health caller")
            )
        )
        assertFalse(
            RootFlow.isUntrustedHealthCallerError(
                SecurityException("Permission Denial: other error")
            )
        )
        assertFalse(RootFlow.isUntrustedHealthCallerError(SecurityException()))
    }

    @Test
    fun rootLiveHealthFallbackRequiresVerifiedPackageSignerRejectionAndLiveModule() {
        assertTrue(
            RootFlow.shouldUseRootLiveHealthFallback(
                packageReady = true,
                untrustedHealthCaller = true,
                moduleLoaded = true
            )
        )
        assertFalse(
            RootFlow.shouldUseRootLiveHealthFallback(
                packageReady = false,
                untrustedHealthCaller = true,
                moduleLoaded = true
            )
        )
        assertFalse(
            RootFlow.shouldUseRootLiveHealthFallback(
                packageReady = true,
                untrustedHealthCaller = false,
                moduleLoaded = true
            )
        )
        assertFalse(
            RootFlow.shouldUseRootLiveHealthFallback(
                packageReady = true,
                untrustedHealthCaller = true,
                moduleLoaded = false
            )
        )
    }

    @Test
    fun rootSystemUiHealthReceiptParsingIsFailClosed() {
        assertEquals(
            RootFlow.SystemUiLiveHealth(overviewReady = true, homeReady = true),
            RootFlow.parseRootSystemUiHealth(listOf("ROOT_UI_HEALTH overview=1 home=1"))
        )
        assertEquals(
            RootFlow.SystemUiLiveHealth(overviewReady = true, homeReady = false),
            RootFlow.parseRootSystemUiHealth(listOf("ROOT_UI_HEALTH overview=1 home=0"))
        )
        assertEquals(
            RootFlow.SystemUiLiveHealth(overviewReady = false, homeReady = true),
            RootFlow.parseRootSystemUiHealth(listOf("ROOT_UI_HEALTH overview=0 home=1"))
        )
        assertEquals(
            RootFlow.SystemUiLiveHealth(overviewReady = false, homeReady = false),
            RootFlow.parseRootSystemUiHealth(listOf("ROOT_UI_HEALTH overview=0 home=0"))
        )
        assertEquals(null, RootFlow.parseRootSystemUiHealth(emptyList()))
        assertEquals(
            null,
            RootFlow.parseRootSystemUiHealth(listOf("ROOT_UI_HEALTH overview=2 home=1"))
        )
        assertEquals(
            null,
            RootFlow.parseRootSystemUiHealth(
                listOf(
                    "ROOT_UI_HEALTH overview=1 home=1",
                    "ROOT_UI_HEALTH overview=1 home=1"
                )
            )
        )
    }

    @Test
    fun rootSystemUiHealthScriptSupportsLayeredMountsAndThirdPartyLaunchers() {
        val script = RootFlow.rootSystemUiHealthScript()
        assertTrue(
            script.contains(
                "HOME_STOCK_HASH='d69adf660a95ff156b02ff2f08e52c0c4acf0bdbb5fa8c3b7c5dd48b96138d45'"
            )
        )
        assertTrue(
            script.contains(
                "SYSTEMUI_STOCK_HASH='83d1cf22a48b864351c4e3fde0f6463f54806819d12b5abd5596275f7e2b6f20'"
            )
        )
        assertTrue(script.contains("/proc/1/mountinfo"))
        assertTrue(script.contains("scr01_overview_bridge\\/generated\\/SystemUI\\.apk"))
        assertTrue(script.contains("\\/adb\\/modules\\/.*\\/MHSHome\\.apk"))
        assertTrue(script.contains("android.intent.category.HOME"))
    }
}
