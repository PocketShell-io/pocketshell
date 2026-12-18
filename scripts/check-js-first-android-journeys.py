#!/usr/bin/env python3
"""Check Android journey dispatch for the JS-first app and legacy app2.

The JS path is deliberately a dispatch guard, not a feature-coverage claim. It
proves that each journey-shaped androidTest class is selected by one of the
nineteen packaged lanes, and that the lane's exact method
contract agrees with both its source and result checker. The independent
24-class feature qualification gate independently requires their real JUnit execution.

Usage:
  scripts/check-js-first-android-journeys.py [--repo-root DIR]
  scripts/check-js-first-android-journeys.py --self-test
"""

from __future__ import annotations

import argparse
import ast
import contextlib
import io
import re
import sys
import tempfile
from dataclasses import dataclass
from pathlib import Path
from typing import Iterable


@dataclass(frozen=True)
class LaneContract:
    name: str
    class_name: str
    child_runner: str
    result_checker: str
    methods: frozenset[str]
    additional_classes: tuple[tuple[str, frozenset[str]], ...] = ()

    def classes(self) -> tuple[tuple[str, frozenset[str]], ...]:
        return ((self.class_name, self.methods),) + self.additional_classes


LANES = (
    LaneContract(
        name="smoke",
        class_name="com.pocketshell.app.smoke.JsShellPackagedSmokeTest",
        child_runner="scripts/connected-js-smoke.sh",
        result_checker="scripts/check-js-smoke-results.py",
        methods=frozenset(
            {
                "launchShowsVerifiedSourcesAndAssetIdentity",
                "singleOpenDocumentDataUriIsIncludedAndDeduplicated",
                "packagedAndroidAdaptersDeliverSharedTextAndExactFileBytes",
                "packagedMultipleShareReadsStandardStreamListWithoutClipData",
                "settingsAndAndroidBackReturnHome",
                "injectedInputProbeFailsClosedWhileAnotherWindowOwnsFocus",
                "safeAreaBottomInsetBridgeCarriesANonZeroInset",
                "composerInputStaysAboveImeWithinSafeArea",
                "pageReloadsKeepFirstNativeCallAnswered",
                "injectedTapStaysATapWhenItsUpArrivesLate",
            }
        ),
    ),
    LaneContract(
        name="lifecycle",
        class_name="com.pocketshell.app.smoke.J06BackgroundGraceReturnJourney",
        child_runner="scripts/connected-js-lifecycle.sh",
        result_checker="scripts/check-js-lifecycle-results.py",
        methods=frozenset({"sshSessionSwitchingGraceAndAbruptServerDropReconnectAgainstDockerFixture"}),
    ),
    LaneContract(
        name="usage-ports",
        class_name="com.pocketshell.app.smoke.J13PortForwardOpenJourney",
        child_runner="scripts/connected-js-usage-ports.sh",
        result_checker="scripts/check-js-usage-ports-results.py",
        methods=frozenset({"usageAndPortForwardingPoliciesUseDockerAndNativePlugin"}),
        additional_classes=(("com.pocketshell.app.smoke.J12UsagePanelJourney", frozenset({"realHostQuotasRenderInUsagePanel"})),),
    ),
    LaneContract(
        name="files",
        class_name="com.pocketshell.app.smoke.J10FilesBrowseEditJourney",
        child_runner="scripts/connected-js-files-docker.sh",
        result_checker="scripts/check-js-files-results.py",
        methods=frozenset({"browseEditConflictAndTransferFilesWithinTheConfiguredRoot"}),
    ),
    LaneContract(
        name="composer-docker",
        class_name="com.pocketshell.app.smoke.J07ComposerSendJourney",
        child_runner="scripts/connected-js-composer-docker.sh",
        result_checker="scripts/check-js-composer-journey-results.py",
        methods=frozenset({"composerWritesUtf8AndMultilineInsertAndRetainsAfterDrop"}),
        additional_classes=(
            ("com.pocketshell.app.smoke.J08VoiceDictationJourney", frozenset({
                "dictatedDraftSurvivesScreenOffAndProcessRestart", "noSpeechWarningsKeepTheNativeKeyboardAndDraft",
            })),
            ("com.pocketshell.app.smoke.J08VoiceProductionProviderJourney", frozenset({"realProviderStartReturnsWithoutCrashingTheProcess"})),
        ),
    ),
    LaneContract(
        name="hotkeys-docker",
        class_name="com.pocketshell.app.smoke.J23InlineDictationJourney",
        child_runner="scripts/connected-js-hotkeys-docker.sh",
        result_checker="scripts/check-js-hotkeys-journey-results.py",
        methods=frozenset({"fastKeysStayReachableAndWriteExactBytesAcrossImeBackAndReconnect"}),
        # #3158: the shared shell's dock -- the one a phone boots. J23 alone
        # proved only the legacy shell's dock, which users no longer reach.
        additional_classes=(("com.pocketshell.app.smoke.J30FastKeyDockJourney",
                             frozenset({"dockAnswersApprovalPromptWithExactBytesImeClosedAndOpen"})),),
    ),
    LaneContract(
        name="settings",
        class_name="com.pocketshell.app.smoke.J16SettingsSupportJourney",
        child_runner="scripts/connected-js-settings.sh",
        result_checker="scripts/check-js-settings-results.py",
        methods=frozenset(
            {
                "j16SupportReportsCaptureNativeRuntimeAndSshFailuresAndExport",
                "j24SettingsDestinationsReachableWithAndroidBackAndPersist",
                "reconnectWhenIReturnOffWaitsThenReconnectsSameSession",
            }
        ),
    ),
    LaneContract(
        name="voice-settings",
        class_name="com.pocketshell.app.smoke.J24SettingsReachJourney",
        child_runner="scripts/connected-js-voice-settings.sh",
        result_checker="scripts/check-js-voice-settings-results.py",
        methods=frozenset({"voiceLanguageAndSilenceControlsPersistAcrossNavigationAndActivityRelaunch"}),
    ),
    LaneContract(
        name="shared-app",
        class_name="com.pocketshell.app.smoke.J01ConnectAndTrustJourney",
        child_runner="scripts/connected-js-shared-app.sh",
        result_checker="scripts/check-js-shared-app-results.py",
        methods=frozenset({'firstContactHostKeyAsksAndHonoursRejectOnceAndAlways', 'changedHostKeyIsRefusedWithVisibleMessage'}),
        additional_classes=(
            ("com.pocketshell.app.smoke.J02SessionTreeListJourney", frozenset({'sharedAppSwitchesSessionTabsKeepingEachTerminal', 'sharedAppListsAttachesAndTypesIntoFixtureSession'})),
            ("com.pocketshell.app.smoke.J03AttachAndTypeJourney", frozenset({'sharedTerminalDeliversImeEditsAsExactBytes'})),
            ("com.pocketshell.app.smoke.J05ReconnectAfterDropJourney", frozenset({'sharedAppSilentlyRejoinsWhenOnlyTheAttachClientDies', 'sharedAppRecoversAbruptServerDropWithOneControllerReconnect'})),
            ("com.pocketshell.app.smoke.J14StopSessionJourney", frozenset({'sharedAppReportsARealSessionEndWithoutReconnecting', 'stopSessionFromTabKillsItOnTheHost'})),
            ("com.pocketshell.app.smoke.J15TerminalScrollJourney", frozenset({'scrollTerminalDoesNotSendInputBytes'})),
            ("com.pocketshell.app.smoke.J19HostFormImeJourney", frozenset({'tunnelFormSubmitRemainsReachableWithTheIme', 'hostFormSubmitRemainsReachableWithTheIme'})),
            ("com.pocketshell.app.smoke.J21HostAddConnectJourney", frozenset({'hostAddedThroughFormConnectsToFixture','guestSshConnectsWithoutGoogleOrVaultAndTypesIntoRealHost'})),
            ("com.pocketshell.app.smoke.J33ResumeNeverSignsInJourney", frozenset({'resumeOnATerminalNeverOpensSignInWhileTheSilentPathFails'})),
            ("com.pocketshell.app.smoke.J25AndroidBackJourney", frozenset({'androidBackWalksSubviewsThenHostListThenBackgrounds'})),
            ("com.pocketshell.app.smoke.J11ShareUploadJourney", frozenset({"androidSingleShareReachesTheChosenSessionOnTheRealHost", "androidShareStreamsReachTheChosenSessionOnTheRealHost"})),
            ("com.pocketshell.app.smoke.J20ComposerUploadProgressJourney", frozenset({"aThreeFileUploadShowsTheBarMidFlightAndLeavesNoResidueAfterCompletion"})),
            ("com.pocketshell.app.smoke.J31ComposerAttachPhotosJourney", frozenset({"pickedPhonePhotosLandByteExactOnTheHost", "overLimitFileShowsAReadableChipErrorWithoutADiagnostic", "cancellingMidUploadLeavesNothingOnTheHost"})),
            ("com.pocketshell.app.smoke.J28CdKeepsTerminalJourney", frozenset({"cdInsideOpenShellKeepsTheTerminalMounted"})),
            ("com.pocketshell.app.smoke.J27NewSessionAndFilesJourney", frozenset({"newSessionFolderPickerAndFilesEditWorkOnTheRealHost"})),
            ("com.pocketshell.app.smoke.J29TuiRedrawNoDiagJourney", frozenset({"antigravityTrustPromptRedrawsWithoutErrorOrStall", "diagToastClearsTheStatusBarWithPlainWordsAndCopyDetails"})),
        ),
    ),
    LaneContract(
        name="s1-layout",
        class_name="com.pocketshell.app.smoke.J26S1LayoutJourney",
        child_runner="scripts/connected-js-s1-layout.sh",
        result_checker="scripts/check-js-s1-layout-results.py",
        methods=frozenset({"hitTargetsAndWorkspaceBottomHoldAtPhoneWidth"}),
    ),
    LaneContract(
        name="voice-composer",
        class_name="com.pocketshell.app.smoke.J32VoiceComposerJourney",
        child_runner="scripts/connected-js-voice-composer.sh",
        result_checker="scripts/check-js-voice-composer-results.py",
        methods=frozenset(
            {
                "a1_oneTapListensStreamsPartialsUntilExplicitStopThenInsertsWithoutEnter",
                "a2_stopThenSendDeliversExactBytesWithEnter",
                "a3_homeWhileListeningStopsWithoutWriting",
                "a4_sessionSwitchWhileListeningStopsWithoutWriting",
            }
        ),
    ),
    LaneContract(
        name="key-vault-docker",
        class_name="com.pocketshell.app.smoke.J04CreateSessionJourney",
        child_runner="scripts/connected-js-key-vault-docker.sh",
        result_checker="scripts/check-js-key-vault-results.py",
        methods=frozenset({"importsEncryptedDocumentConnectsAndKeepsSecretsOutOfWebViewState"}),
        additional_classes=(("com.pocketshell.app.smoke.J17HostToolsJourney",
                             frozenset({"pastesKeySharesPublicKeyAndInstallsGeneratedKeyOnHost"})),),
    ),
    LaneContract(
        name="forward-service",
        class_name="com.pocketshell.app.smoke.J18AutoForwardResumeJourney",
        child_runner="scripts/connected-js-forward-service.sh",
        result_checker="scripts/check-js-forward-service-results.py",
        methods=frozenset({"automaticForwardStartsWithoutPortsAndSurvivesResume"}),
        additional_classes=(("com.pocketshell.app.smoke.J22ForwardServiceFgsJourney",
                             frozenset({"foregroundServiceKeepsTunnelInBackgroundAndNotificationStopsIt"})),),
    ),
    LaneContract(
        name="account-sync",
        class_name="com.pocketshell.app.smoke.AccountSyncJourneyTest",
        child_runner="scripts/connected-js-account-sync.sh",
        result_checker="scripts/check-js-account-sync-results.py",
        methods=frozenset(
            {
                "googleSignInSyncsDesktopHostsKeepsCrossClientFieldsAndSignOutClearsToken",
                "unavailableGoogleSignInExplainsWhichPackageNeedsRegistering",
                "theSignInOutlivesTheIdTokenHourAndSignOutEndsTheSession",
            }
        ),
    ),
    LaneContract(
        name="account-picker",
        class_name="com.pocketshell.app.smoke.SharedAccountPickerJourneyTest",
        child_runner="scripts/connected-js-account-picker.sh",
        result_checker="scripts/check-js-account-picker-results.py",
        methods=frozenset(
            {
                "sharedTrustedPickerNeverAdoptsUntrustedAccountRowsAfterSignInOrSettingsSync",
                "legacyHomeListsAccountHostsAgainAfterRestartOnceUnlocked",
                "offlineFirstSavedServersOpenAtOnceWhileSyncIsStalled",
                "offlineFirstFailingSyncIsQuietRetriesAndKeepsOrder",
                "offlineFirstRevokedAccountKeepsServersAndAsksToSignInAgain",
                "offlineFirstResumeWithARevokedTokenNeverOpensSignIn",
                "offlineFirstSyncTransportGetsPastADeadKeepAliveSocketQuickly",
            }
        ),
    ),
    LaneContract(
        name="gateway-docker",
        class_name="com.pocketshell.app.smoke.GatewayDockerJourneyTest",
        child_runner="scripts/connected-js-gateway-docker.sh",
        result_checker="scripts/check-js-gateway-results.py",
        methods=frozenset(
            {
                "refusesPinMismatchUnverifiedTokenUnknownAndOfflineDevicesBeforeAnyLogin",
                "dialsTheEnrolledHostThroughTheGatewayListsAttachesTypesResizesAndReconnects",
                "dialsTheGatewayHostWithTheAccountVaultKeyAfterOneUnlockAndNoKeyPicker",
                "connectsTrustedVaultServerWithoutManualPairingAndCreatesHomeTerminal",
                "recoversNativeAuthLossWithoutSignOutAndPreservesVaultTrustBeforeRealTerminal",
                "opensATrustedServerToARealTerminalWhileTheIdentityCheckIsStalled",
                "onboardingExistingVaultRequiresGoogleThenRejectsWrongPhraseBeforeOneUnlockAndRealTerminal",
                "onboardingCreatesMissingVaultAtomicallyInAppAndReopensItWithoutWeb",
                "usesAccountOnlyDirectSshAlongsideTrustedGatewayForRealTerminals",
                "revivesTheGatewayConnectionASignInLossStranded",
            }
        ),
    ),
    LaneContract(
        name="account-vault",
        class_name="com.pocketshell.app.smoke.SharedVaultDockerJourneyTest",
        child_runner="scripts/connected-js-account-vault-docker.sh",
        result_checker="scripts/check-js-account-vault-results.py",
        methods=frozenset(
            {
                "typeEveryTimeUnlockDialsTheWebSavedKeyWithNoKeyPicker",
                "seedRememberedVaultForProcessRestart",
                "rememberOnThisDeviceUnlocksSilentlyNextLaunchAndSignOutForgets",
            }
        ),
    ),
    LaneContract(
        name="durable-storage",
        class_name="com.pocketshell.app.smoke.DurableStorageRestartJourneyTest",
        child_runner="scripts/connected-js-durable-storage.sh",
        result_checker="scripts/check-js-durable-storage-results.py",
        methods=frozenset({"userDataWritesSurviveForceStopShortlyAfterAcknowledgement"}),
    ),
    # Signed 0.5.6-to-candidate upgrade: one exact method per instrumentation
    # cycle, selected as `class=...#$method` from literal run_cycle calls.
    LaneContract(
        name="signed-upgrade",
        class_name="com.pocketshell.app.migration.InstalledDataMigrationJourneyTest",
        child_runner="scripts/connected-js-key-vault-signed-upgrade.sh",
        result_checker="scripts/check-js-signed-upgrade-results.py",
        methods=frozenset(
            {
                "startupStagesLegacyDataAndLeavesOriginalFilesUntouched",
                "malformedEncryptedPreferencesAppearInPackagedWebView",
                "malformedPrivateKeyAppearsInPackagedWebViewAndLeavesSourceUntouched",
            }
        ),
    ),
)

# #3158: a plain launch lets MainActivity pick the shell, and under
# instrumentation it picks the LEGACY shell while a phone boots the shared one.
# That is how J23 stayed green on a fast-key dock users no longer had. Every
# androidTest launch must name its shell (SharedShellLaunch / LegacyShellLaunch).
IMPLICIT_SHELL_LAUNCH = re.compile(r"\bActivityScenario\s*\.\s*launch\s*\(\s*MainActivity\s*\.\s*class\s*\)")

JOURNEY_SUFFIX = re.compile(r"(?:E2eTest|DockerTest|JourneyTest|SmokeTest|Journey)$")
ISSUE_JUSTIFICATION = re.compile(
    r"CI_JOURNEY_SUITE_JUSTIFIED:\s*(#[1-9][0-9]*)\s+([^\r\n]+)"
)


@dataclass
class Finding:
    kind: str
    value: str
    detail: str = ""


def _read(path: Path, label: str, findings: list[Finding]) -> str:
    try:
        return path.read_text(encoding="utf-8")
    except OSError as exc:
        findings.append(Finding("ERROR", f"cannot read {label}: {exc}"))
        return ""


def _strip_shell_comments(source: str) -> str:
    # The relevant dispatch tokens contain no shell quoting, so stripping
    # full-line and trailing comments is sufficient while avoiding a false hit
    # on documentation that names a lane but does not execute it.
    lines = []
    for line in source.splitlines():
        if line.lstrip().startswith("#"):
            continue
        lines.append(line.split(" #", 1)[0])
    return "\n".join(lines)


def _script_invokes(source: str, script: str) -> bool:
    active = _strip_shell_comments(source)
    active = re.sub(r"\\\s*\n", " ", active)
    quoted = r"[\"']?" + re.escape(script) + r"[\"']?"
    return re.search(rf"(?m)^\s*(?:if\s+)?{quoted}(?:\s|$)", active) is not None


SHARED_APP_SELECTION_REGRESSION_CLASS = "com.pocketshell.app.ime.ScriptedImeSelectionTest"


def _class_selector_matches(source: str, contract: LaneContract) -> bool:
    active = _strip_shell_comments(source)
    active = re.sub(r"\\\s*\n", " ", active)
    selector = "-Pandroid.testInstrumentationRunnerArguments.class="
    group = next((lane for lane in LANES if lane.child_runner == contract.child_runner), contract)
    expected_classes = {name for name, _ in group.classes()}
    if contract.name == "account-vault":
        phases = re.findall(r"(?m)^\s*run_vault_method\s+([A-Za-z_]\w*)(?=\s|$)", active)
        return (set(phases) == set(contract.methods) and len(phases) == len(contract.methods)
                and bool(re.search(rf"(?m)^\s*test_class=['\"]{re.escape(contract.class_name)}['\"]\s*$", active))
                and '-e class "$test_class#$method"' in active
                and bool(re.search(r'\bshell\s+am\s+instrument[^\n;]*\$\{phase_args\[@\]\}', active)))
    if contract.name == "composer-docker" and group.additional_classes:
        phase_pairs = re.findall(r'test_class="([\w.]+)"\s+test_method="([\w]+)"', active)
        expected_pairs = {(name, method) for name, methods in group.classes() for method in methods}
        return (set(phase_pairs) == expected_pairs and len(phase_pairs) == len(expected_pairs)
                and '-e class "$test_class#$test_method"' in active
                and bool(re.search(r'\bshell\s+am\s+instrument[^\n;]*\$\{phase_args\[@\]\}', active)))
    if contract.name == "key-vault-docker" and group.additional_classes:
        expected_pairs = {(name.rsplit('.', 1)[-1], method) for name, methods in group.classes() for method in methods}
        declarations = re.findall(r'(?:local\s+)?journey_class=([A-Za-z_]\w*)', active)
        cycles = re.findall(r'(?m)^\s*run_cycle\s+\S+\s+([A-Za-z_]\w*)(?=\s)', active)
        return (set(declarations) == {name for name, _ in expected_pairs}
                and set(cycles) == {method for _, method in expected_pairs}
                and len(cycles) == len(expected_pairs)
                and 'com.pocketshell.app.smoke.$journey_class#$method' in active)
    if group.additional_classes or contract.name == "shared-app":
        if contract.name == "shared-app":
            expected_classes.add(SHARED_APP_SELECTION_REGRESSION_CLASS)
        values = re.findall(re.escape(selector) + r"([^\s'\"\\]+)", active)
        if len(values) != 1:
            return False
        selected = values[0].split(",")
        return len(selected) == len(expected_classes) and set(selected) == expected_classes
    # Most lanes select their class through Gradle. The composer lane directly
    # invokes Android instrumentation and forwards its selector via an array.
    direct = re.search(
        r"['\"]?" + re.escape(selector) + re.escape(contract.class_name)
        + r"(?:#(?P<method>[A-Za-z_$][\w$]*))?['\"]?(?:\s|$)",
        active,
    )
    if direct is not None:
        selected_method = direct.group("method")
        if selected_method is not None and selected_method.startswith("$"):
            # A per-cycle `#$method` selector is exact only when every literal
            # run_cycle call names a contract method and together they cover it.
            cycles = re.findall(r"(?m)^\s*run_cycle\s+\S+\s+([A-Za-z_][\w]*)(?=\s)", active)
            return bool(cycles) and len(cycles) == len(set(cycles)) and set(cycles) == set(contract.methods)
        if selected_method is not None and contract.methods != {selected_method}:
            return False
        return True
    gradle_variable_match = re.search(
        rf"(?m)^\s*test_class=['\"]{re.escape(contract.class_name)}['\"]\s*$",
        active,
    ) and re.search(r"['\"]?" + re.escape(selector) + r"\$test_class['\"]?(?:\s|$)", active)
    if gradle_variable_match:
        return True

    # Prove the exact class value is bound to the instrumentation class
    # argument and that the argument array is consumed by am instrument.
    if re.search(
        rf"(?m)^\s*test_class=['\"]{re.escape(contract.class_name)}['\"]\s*$",
        active,
    ) is None:
        return False
    phase_args = re.search(r"(?s)\bphase_args\s*=\s*\((.*?)\)", active)
    if phase_args is None or re.search(
        r"(?:^|\s)-e\s+class\s+[\"']?\$test_class[\"']?(?=\s|$)",
        phase_args.group(1),
    ) is None:
        return False
    return any(
        re.search(r"\$\{phase_args\[@\]\}", invocation.group(1))
        for invocation in re.finditer(r"\bshell\s+am\s+instrument\b([^\n;]*)", active)
    )


def _checker_contract(source: str, contract: LaneContract) -> tuple[str | None, set[str] | None]:
    try:
        tree = ast.parse(source)
    except SyntaxError:
        return None, None
    values: dict[str, object] = {}

    def literal(node):
        if isinstance(node, ast.Name):
            return values[node.id]
        if isinstance(node, ast.Constant):
            return node.value
        if isinstance(node, (ast.Tuple, ast.List, ast.Set)):
            entries = [literal(item) for item in node.elts]
            return tuple(entries) if isinstance(node, ast.Tuple) else (set(entries) if isinstance(node, ast.Set) else entries)
        if isinstance(node, ast.Dict):
            return {literal(key): literal(value) for key, value in zip(node.keys, node.values)}
        if isinstance(node, ast.Call) and isinstance(node.func, ast.Name) and node.func.id in {"frozenset", "set"} and len(node.args) == 1:
            return frozenset(literal(node.args[0]))
        raise ValueError("not a literal contract")

    for node in tree.body:
        if isinstance(node, ast.Assign):
            for target in node.targets:
                if isinstance(target, ast.Name):
                    try:
                        values[target.id] = literal(node.value)
                    except (KeyError, ValueError, TypeError):
                        pass
    mapping = values.get("METHOD_CLASSES")
    if isinstance(mapping, dict):
        return contract.class_name, {method for method, class_name in mapping.items() if class_name == contract.class_name}
    phases = values.get("PHASE_IDENTITIES")
    if isinstance(phases, dict):
        return contract.class_name, {method for class_name, method in phases.values() if class_name == contract.class_name}
    class_name = values.get("REQUIRED_CLASS")
    methods = values.get("REQUIRED_METHODS")
    if methods is None and values.get("REQUIRED_METHOD") is not None:
        methods = {values["REQUIRED_METHOD"]}
    if not isinstance(class_name, str) or not isinstance(methods, (set, frozenset)):
        return None, None
    if not all(isinstance(method, str) for method in methods):
        return None, None
    return class_name, set(methods)


def _strip_java_non_code(source: str) -> tuple[str, list[str]]:
    """Blank comments and literals while preserving newlines; return comments too."""
    chars = list(source)
    comments: list[str] = []

    def blank(start: int, end: int) -> None:
        for index in range(start, end):
            if chars[index] not in "\r\n":
                chars[index] = " "

    def quoted_end(start: int, delimiter: str, text_block: bool = False) -> int:
        index = start + len(delimiter)
        while index < len(source):
            if source.startswith(delimiter, index):
                slashes = 0
                probe = index - 1
                while probe >= start and source[probe] == "\\":
                    slashes += 1
                    probe -= 1
                if slashes % 2 == 0:
                    return index + len(delimiter)
                index += len(delimiter)
            elif not text_block and source[index] == "\\":
                index += 2
            else:
                index += 1
        return len(source)

    index = 0
    while index < len(source):
        if source.startswith("//", index):
            end = source.find("\n", index)
            if end < 0:
                end = len(source)
            comments.append(source[index:end])
            blank(index, end)
            index = end
        elif source.startswith("/*", index):
            close = source.find("*/", index + 2)
            end = len(source) if close < 0 else close + 2
            comments.append(source[index:end])
            blank(index, end)
            index = end
        elif source.startswith('"""', index):
            end = quoted_end(index, '"""', text_block=True)
            blank(index, end)
            index = end
        elif source[index] in {'"', "'"}:
            end = quoted_end(index, source[index])
            blank(index, end)
            index = end
        else:
            index += 1
    return "".join(chars), comments


def _source_test_methods(source: str) -> set[str]:
    # These sources are Java AndroidJUnit4 tests. Comments, regular literals,
    # char literals and Java text blocks cannot supply fake @Test declarations.
    cleaned, _comments = _strip_java_non_code(source)
    pattern = re.compile(
        r"@Test\b(?:\s*\([^)]*\))?\s+(?:@\w+(?:\([^)]*\))?\s+)*"
        r"(?:(?:public|protected|private|static|final|synchronized)\s+)*"
        r"[\w$<>.?\[\]]+\s+([A-Za-z_$][\w$]*)\s*\("
    )
    return set(pattern.findall(cleaned))


def _fqcn_for_source(path: Path, root: Path, source: str) -> tuple[str, str]:
    code, _comments = _strip_java_non_code(source)
    package = re.search(r"(?m)^\s*package\s+([A-Za-z_][\w.]*)\s*;?", code)
    class_decl = re.search(r"\b(?:class|interface|enum)\s+([A-Za-z_$][\w$]*)", code)
    if package is None or class_decl is None:
        relative = path.relative_to(root).with_suffix("")
        return ".".join(relative.parts), ""
    return f"{package.group(1)}.{class_decl.group(1)}", class_decl.group(1)


def _valid_justification(source: str) -> str | None:
    # Accept only source comments, so a marker embedded in a string does not
    # become an exemption. Support line comments and Javadocs, which are used
    # by both the Java test source and the Kotlin legacy suite.
    _code, comments = _strip_java_non_code(source)
    for comment in comments:
        for match in ISSUE_JUSTIFICATION.finditer(comment):
            reason = match.group(2).strip()
            # Issue reference plus a short concrete reason; reject marker-only
            # or generic "later" escape hatches.
            if len(reason) >= 16 and len(reason.split()) >= 3:
                return f"{match.group(1)} {reason}"
    return None


def check_js(repo_root: Path) -> list[Finding]:
    findings: list[Finding] = []
    android_test_root = repo_root / "android/app/src/androidTest"
    dispatcher_path = repo_root / "scripts/ci-js-first-packaged-lanes.sh"
    dispatcher = _read(dispatcher_path, "JS-first packaged lane dispatcher", findings)
    if not android_test_root.is_dir():
        findings.append(Finding("ERROR", "JS androidTest root is missing; refusing a zero-class pass"))
        return findings
    if not dispatcher.strip():
        findings.append(Finding("ERROR", "JS-first packaged lane dispatcher is empty; refusing a zero-lane pass"))
        return findings

    # A fixed nineteen-lane inventory makes an empty/partially deleted registry a
    # hard error. This is the current packaged suite only, not the 24-class
    # feature-journey inventory in scripts/js-journey-class-manifest.json.
    required_lanes = {
        "smoke",
        "lifecycle",
        "usage-ports",
        "files",
        "composer-docker",
        "key-vault-docker",
        "shared-app",
        "signed-upgrade",
        "settings",
        "voice-settings",
        "forward-service",
        "durable-storage",
        "hotkeys-docker",
        "account-sync",
        "account-picker",
        "gateway-docker",
        "account-vault",
        "s1-layout",
        "voice-composer",
    }
    if {lane.name for lane in LANES} != required_lanes:
        findings.append(Finding("ERROR", "required nineteen-lane packaged journey inventory changed"))

    expanded = [LaneContract(lane.name, name, lane.child_runner, lane.result_checker, methods)
                for lane in LANES for name, methods in lane.classes()]
    for lane in expanded:
        if not _script_invokes(dispatcher, lane.child_runner):
            findings.append(Finding("ERROR", f"dispatcher does not execute {lane.child_runner}"))
            continue
        child = _read(repo_root / lane.child_runner, f"{lane.name} lane selector", findings)
        if not child:
            continue
        if not _class_selector_matches(child, lane):
            findings.append(
                Finding("ERROR", f"{lane.name} selector does not dispatch exact class {lane.class_name}")
            )
        if not _script_invokes(child, f"$ROOT_DIR/{lane.result_checker}"):
            findings.append(
                Finding("ERROR", f"{lane.name} lane does not execute result contract {lane.result_checker}")
            )
        checker_source = _read(repo_root / lane.result_checker, f"{lane.name} result checker", findings)
        checker_class, checker_methods = _checker_contract(checker_source, lane)
        if checker_class != lane.class_name or checker_methods != set(lane.methods):
            findings.append(
                Finding(
                    "ERROR",
                    f"{lane.name} result checker contract drift: expected {lane.class_name}"
                    f" methods={','.join(sorted(lane.methods))}; found {checker_class or '<missing>'}"
                    f" methods={','.join(sorted(checker_methods or set()))}",
                )
            )

    files = sorted(
        path
        for path in android_test_root.rglob("*")
        if path.is_file() and path.suffix in {".java", ".kt"}
    )
    if not files:
        findings.append(Finding("ERROR", "JS androidTest root contains zero source classes; refusing a vacuous J1 pass"))
        return findings

    actual_journey_classes: dict[str, tuple[Path, str, str]] = {}
    known_classes = {lane.class_name for lane in expanded}
    for path in files:
        source = _read(path, f"androidTest source {path.relative_to(repo_root)}", findings)
        code, _comments = _strip_java_non_code(source)
        if IMPLICIT_SHELL_LAUNCH.search(code):
            findings.append(
                Finding(
                    "ERROR",
                    f"{path.relative_to(repo_root)} launches MainActivity without naming a shell; under instrumentation that"
                    " silently boots the legacy shell a phone no longer boots (#3158). Use SharedShellLaunch.intent()"
                    " or LegacyShellLaunch.intent()",
                )
            )
        package = re.search(r"(?m)^\s*package\s+([A-Za-z_][\w.]*)\s*;?", code)
        package_name = package.group(1) if package else ""
        if re.search(r"\babstract\s+class\b", code) and not _source_test_methods(source):
            continue
        declarations = re.findall(r"\b(?:class|interface|enum)\s+([A-Za-z_$][\w$]*)", code)
        candidates = [
            simple_name
            for simple_name in declarations
            if JOURNEY_SUFFIX.search(simple_name)
            or f"{package_name}.{simple_name}" in known_classes
        ]
        if not candidates and not declarations and JOURNEY_SUFFIX.search(path.stem):
            candidates = [path.stem]
        if len(candidates) > 1:
            findings.append(
                Finding(
                    "ERROR",
                    f"multiple journey-shaped class declarations in {path.relative_to(repo_root)}; split them so J1 can prove each selector",
                )
            )
        for simple_name in candidates:
            fqcn = f"{package_name}.{simple_name}" if package_name else simple_name
            actual_journey_classes[fqcn] = (path, source, simple_name)

    if not actual_journey_classes:
        findings.append(Finding("ERROR", "JS androidTest root contains zero journey-shaped classes; refusing a vacuous J1 pass"))
        return findings

    by_class = {lane.class_name: lane for lane in expanded}
    wired_classes: set[str] = set()
    for class_name, lane in by_class.items():
        source_record = actual_journey_classes.get(class_name)
        if source_record is None:
            findings.append(Finding("ERROR", f"required dispatched journey class is missing: {class_name}"))
            continue
        path, source, _ = source_record
        methods = _source_test_methods(source)
        if methods != set(lane.methods):
            findings.append(
                Finding(
                    "ERROR",
                    f"{lane.name} source methods drift for {class_name}: expected "
                    f"{','.join(sorted(lane.methods))}; found {','.join(sorted(methods)) or '<none>'}",
                )
            )
        if _valid_justification(source):
            findings.append(
                Finding(
                    "ERROR",
                    f"{lane.name} class {class_name} is dispatched but still carries a CI_JOURNEY_SUITE_JUSTIFIED exclusion",
                )
            )
        wired_classes.add(class_name)
        findings.append(Finding("WIRED", class_name, f"{lane.name}: {','.join(sorted(lane.methods))}"))

    for class_name, (path, source, _simple_name) in sorted(actual_journey_classes.items()):
        if class_name in by_class:
            continue
        justification = _valid_justification(source)
        if justification:
            findings.append(Finding("JUSTIFIED", class_name, justification))
        else:
            findings.append(
                Finding(
                    "NEW",
                    class_name,
                    f"{path.relative_to(repo_root)} is not dispatched; add a packaged lane or an issue-backed CI_JOURNEY_SUITE_JUSTIFIED reason",
                )
            )

    if not wired_classes:
        findings.append(Finding("ERROR", "zero registered JS journey classes were dispatched"))
    return findings


def _legacy_files(repo_root: Path) -> list[Path]:
    roots = [repo_root / "app2/src/androidTest"]
    shared = repo_root / "shared"
    if shared.is_dir():
        roots.extend(path for path in shared.rglob("src/androidTest") if path.is_dir())
    return sorted(
        path
        for root in roots
        if root.is_dir()
        for path in root.rglob("*")
        if path.is_file() and path.suffix in {".kt", ".java"}
    )


def check_legacy(repo_root: Path) -> list[Finding]:
    """Mirror the stable/main app2 whole-module J1 rule without changing it."""
    findings: list[Finding] = []
    suite_path = repo_root / "scripts/ci-app2-journey-suite.sh"
    suite = _read(suite_path, "legacy app2 journey runner", findings)
    task_match = re.search(r'(?m)^JOURNEY_TASK="([^"]+)"', suite)
    if task_match is None:
        findings.append(Finding("ERROR", "legacy app2 runner has no JOURNEY_TASK"))
        return findings
    args = re.search(r"(?ms)^gradle_args\(\)\s*\{(.*?)^\}", suite)
    if args is None:
        findings.append(Finding("ERROR", "legacy app2 runner has no gradle_args()"))
        return findings
    if re.search(r"testInstrumentationRunnerArguments\.(?:class|package|annotation)=", args.group(1)):
        findings.append(Finding("ERROR", "legacy app2 runner now filters its wholesale class set"))
        return findings
    module = task_match.group(1).removeprefix(":")
    module = module[: module.rfind(":")]
    journey_root = repo_root / module.replace(":", "/") / "src/androidTest"
    if not journey_root.is_dir():
        findings.append(Finding("ERROR", f"legacy whole-module journey root is missing: {journey_root.relative_to(repo_root)}"))
        return findings
    wired: set[str] = set()
    for path in journey_root.rglob("*"):
        if path.is_file() and path.suffix in {".kt", ".java"}:
            source = _read(path, f"legacy androidTest source {path.relative_to(repo_root)}", findings)
            fqcn, _simple = _fqcn_for_source(path, journey_root, source)
            wired.add(fqcn)
    if not wired:
        findings.append(Finding("ERROR", "legacy app2 journey root has zero classes; refusing a vacuous J1 pass"))
        return findings
    for path in _legacy_files(repo_root):
        source = _read(path, f"legacy androidTest source {path.relative_to(repo_root)}", findings)
        fqcn, simple_name = _fqcn_for_source(path, path.parent, source)
        if not re.search(r"(?:E2eTest|DockerTest)$", simple_name or path.stem):
            continue
        if fqcn in wired:
            findings.append(Finding("WIRED", fqcn, "legacy app2 wholesale connected suite"))
        elif re.search(r"CI_JOURNEY_SUITE_JUSTIFIED:\s*[^\s]", source):
            findings.append(Finding("JUSTIFIED", fqcn, "legacy source justification"))
        else:
            findings.append(Finding("NEW", fqcn, "outside app2 wholesale connected suite and unjustified"))
    return findings


def _mode(repo_root: Path, requested: str) -> str:
    if requested != "auto":
        return requested
    if (any((repo_root / f"app2/build.gradle{suffix}").is_file() for suffix in ("", ".kts"))):
        return "legacy"
    if (repo_root / "android/app/src/androidTest").is_dir():
        return "js"
    return "legacy"


def _render(findings: Iterable[Finding]) -> None:
    labels = {"WIRED": "WIRED", "JUSTIFIED": "JUSTIFIED", "NEW": "NEW", "ERROR": "ERROR"}
    for finding in findings:
        suffix = f" — {finding.detail}" if finding.detail else ""
        print(f"J1 {labels[finding.kind]}: {finding.value}{suffix}")


def run_check(repo_root: Path, mode: str = "auto", machine: bool = False) -> int:
    selected = _mode(repo_root, mode)
    findings = check_js(repo_root) if selected == "js" else check_legacy(repo_root)
    if machine:
        for finding in findings:
            print(f"{finding.kind}\t{finding.value}\t{finding.detail}")
    else:
        print(f"J1 mode: {'JS packaged lane dispatch' if selected == 'js' else 'legacy app2 wholesale suite'}")
        _render(findings)
    return 1 if any(item.kind in {"ERROR", "NEW"} for item in findings) else 0


def _write_fixture(
    root: Path,
    lane: LaneContract,
    *,
    omit_selector: bool = False,
    wrong_selector: bool = False,
    omit_checker_method: bool = False,
) -> None:
    android_root = root / "android/app/src/androidTest/java"
    source_path = android_root / Path(*lane.class_name.split(".")).with_suffix(".java")
    source_path.parent.mkdir(parents=True, exist_ok=True)
    methods = sorted(lane.methods)
    source_methods = methods[:-1] if omit_checker_method and methods else methods
    source = "package " + lane.class_name.rsplit(".", 1)[0] + ";\npublic class " + lane.class_name.rsplit(".", 1)[1] + " {\n"
    source += "\n".join(f"@Test public void {method}() {{}}" for method in source_methods)
    source += "\n}\n"
    source_path.write_text(source, encoding="utf-8")

    for extra_name, extra_methods in lane.additional_classes:
        extra_path = android_root / Path(*extra_name.split(".")).with_suffix(".java")
        extra_path.parent.mkdir(parents=True, exist_ok=True)
        extra_path.write_text("package " + extra_name.rsplit(".", 1)[0] + ";\npublic class " + extra_name.rsplit(".", 1)[1]
            + " {\n" + "\n".join("@Test public void " + method + "() {}" for method in sorted(extra_methods)) + "\n}\n")
    dispatcher = root / "scripts/ci-js-first-packaged-lanes.sh"
    dispatcher.parent.mkdir(parents=True, exist_ok=True)
    dispatcher.write_text("#!/bin/sh\n" + "\n".join(lane.child_runner for lane in LANES) + "\n", encoding="utf-8")
    child = root / lane.child_runner
    child.parent.mkdir(parents=True, exist_ok=True)
    if lane.name == "composer-docker" and lane.additional_classes:
        selector = "run_instrumentation_phase() {\n case \"$phase\" in\n"
        for index, (class_name, class_methods) in enumerate(lane.classes()):
            for method in sorted(class_methods):
                selector += 'phase' + method + ') test_class="' + ("wrong.Class" if wrong_selector else class_name) + '"\n test_method="' + method + '" ;;\n'
        selector += 'esac\n local phase_args=(' + ('' if omit_selector else '-e class "$test_class#$test_method" ') + ')\n'
        selector += '"$ADB" shell am instrument -w -r "${phase_args[@]}" "$INSTRUMENTATION_COMPONENT"\n}\n'
    elif lane.name == "key-vault-docker" and lane.additional_classes:
        selector = "local journey_class=" + ("wrong.Class" if wrong_selector else lane.class_name.rsplit('.', 1)[-1]) + "\n"
        for name, class_methods in lane.additional_classes:
            selector += '[[ "$method" != ' + next(iter(class_methods)) + ' ]] || journey_class=' + name.rsplit('.', 1)[-1] + "\n"
        if not omit_selector:
            selector += './gradlew "-Pandroid.testInstrumentationRunnerArguments.class=com.pocketshell.app.smoke.$journey_class#$method"\n'
        for name, class_methods in lane.classes():
            selector += "".join('run_cycle cycle ' + method + ' "$RUN_ID" none\n' for method in sorted(class_methods))
    elif lane.name == "account-vault":
        selected_class = "wrong.Class" if wrong_selector else lane.class_name
        selector = f"test_class='{selected_class}'\n"
        selector += 'phase_args=(-e class "$test_class#$method")\n'
        selector += '"$ADB" shell am instrument -w -r "${phase_args[@]}" "$INSTRUMENTATION_COMPONENT"\n'
        selected_methods = [method for method in methods if not omit_selector or method != "seedRememberedVaultForProcessRestart"]
        selector += "\n".join(f"run_vault_method {method}" for method in selected_methods) + "\n"
    elif lane.name in {"composer-docker", "durable-storage"}:
        selected_class = "wrong.Class" if wrong_selector else lane.class_name
        selector = f"test_class='{selected_class}'\n"
        phase_selector = "" if omit_selector else '-e class "$test_class" '
        selector += "run_instrumentation_phase() {\n"
        selector += f"  local phase_args=({phase_selector}-e composerPhase prepare)\n"
        selector += '  "$ADB" shell am instrument -w -r "${phase_args[@]}" "$INSTRUMENTATION_COMPONENT"\n'
        selector += "}\n"
    elif lane.name == "signed-upgrade":
        target = "wrong.Class" if wrong_selector else lane.class_name
        selector = f'./gradlew "-Pandroid.testInstrumentationRunnerArguments.class={target}#$method"\n'
        cycle_methods = methods[:-1] if omit_selector else methods
        selector += "".join(f'run_cycle cycle{index} {method} "$RUN_ID-{index}" none\n' for index, method in enumerate(cycle_methods))
    else:
        target = "wrong.Class" if (omit_selector or wrong_selector) else ",".join(name for name, _ in lane.classes())
        if lane.name == "shared-app":
            target += "," + SHARED_APP_SELECTION_REGRESSION_CLASS
        selector = f"./gradlew -Pandroid.testInstrumentationRunnerArguments.class={target}\n"
    selector += f'"$ROOT_DIR/{lane.result_checker}" --results-dir "$RESULTS_DIR"\n'
    child.write_text(selector, encoding="utf-8")
    checker = root / lane.result_checker
    checker.parent.mkdir(parents=True, exist_ok=True)
    checker_methods = methods[:-1] if omit_checker_method and methods else methods
    checker_source = "REQUIRED_CLASS = " + repr(lane.class_name) + "\n"
    if len(checker_methods) == 1:
        checker_source += "REQUIRED_METHOD = " + repr(checker_methods[0]) + "\n"
    else:
        checker_source += "REQUIRED_METHODS = frozenset(" + repr(set(checker_methods)) + ")\n"
    if lane.additional_classes:
        checker_source = "METHOD_CLASSES = " + repr({method: name for name, class_methods in lane.classes()
            for method in sorted(class_methods) if not omit_checker_method or method != sorted(lane.methods)[0]}) + "\n"
    checker.write_text(checker_source, encoding="utf-8")


def self_test() -> int:
    checks = 0
    failures = 0

    def probe(label: str, passed: bool, expected: bool) -> None:
        nonlocal checks, failures
        checks += 1
        if passed != expected:
            failures += 1
            print(f"FAIL [{checks}] {label}", file=sys.stderr)
        else:
            print(f"ok [{checks}] {label}")

    def check(root: Path, mode: str) -> int:
        with contextlib.redirect_stdout(io.StringIO()):
            return run_check(root, mode, machine=True)

    with tempfile.TemporaryDirectory(prefix="pocketshell-j1-js-") as temporary:
        root = Path(temporary)
        for lane in LANES:
            _write_fixture(root, lane)
        result = check(root, "auto")
        probe("all nineteen exact packaged lane class/method groups dispatch", result == 0, True)

        shared = next(lane for lane in LANES if lane.name == "shared-app")
        shared_runner = root / shared.child_runner
        complete_shared = shared_runner.read_text(encoding="utf-8")
        pair = ",".join(name for name, _ in shared.classes()) + "," + SHARED_APP_SELECTION_REGRESSION_CLASS
        invalid_selectors = {
            "missing selection regression": shared.class_name,
            "missing real shared-app journeys": SHARED_APP_SELECTION_REGRESSION_CLASS,
            "unknown supplementary class": shared.class_name + ",example.Unknown",
            "duplicate real journey class": pair + "," + shared.class_name,
            "filtered real journey method": shared.class_name + "#" + sorted(shared.methods)[0]
                + "," + SHARED_APP_SELECTION_REGRESSION_CLASS,
        }
        for label, invalid in invalid_selectors.items():
            shared_runner.write_text(complete_shared.replace(pair, invalid), encoding="utf-8")
            probe("shared-app " + label + " fails closed", check(root, "js") != 0, True)
        shared_runner.write_text(complete_shared + "./gradlew -Pandroid.testInstrumentationRunnerArguments.class="
                                 + pair + "\n", encoding="utf-8")
        probe("shared-app overriding class selector fails closed", check(root, "js") != 0, True)
        shared_runner.write_text(complete_shared.replace(pair,
            ",".join(reversed(pair.split(",")))), encoding="utf-8")
        probe("shared-app explicit pair permits either order", check(root, "js") == 0, True)
        shared_runner.write_text(complete_shared, encoding="utf-8")

        dispatcher = root / "scripts/ci-js-first-packaged-lanes.sh"
        full_dispatcher = dispatcher.read_text(encoding="utf-8")
        dispatcher.write_text("", encoding="utf-8")
        probe("empty parent dispatcher fails closed", check(root, "js") != 0, True)
        dispatcher.write_text(full_dispatcher, encoding="utf-8")

        lifecycle = next(lane for lane in LANES if lane.name == "lifecycle")
        dispatcher.write_text(
            "\n".join(line for line in full_dispatcher.splitlines() if line.strip() != lifecycle.child_runner) + "\n",
            encoding="utf-8",
        )
        probe("missing parent dispatcher lane fails", check(root, "js") != 0, True)
        dispatcher.write_text(full_dispatcher, encoding="utf-8")

        upgrade = next(lane for lane in LANES if lane.name == "signed-upgrade")
        dispatcher.write_text(
            "\n".join(line for line in full_dispatcher.splitlines() if line.strip() != upgrade.child_runner) + "\n",
            encoding="utf-8",
        )
        probe("removed signed-upgrade migration lane invocation fails", check(root, "js") != 0, True)
        dispatcher.write_text(
            full_dispatcher.replace(upgrade.child_runner, "# " + upgrade.child_runner), encoding="utf-8"
        )
        probe("commented-out signed-upgrade migration lane fails", check(root, "js") != 0, True)
        dispatcher.write_text(full_dispatcher, encoding="utf-8")
        _write_fixture(root, upgrade, omit_selector=True)
        probe("signed-upgrade runner dropping one migration cycle fails", check(root, "js") != 0, True)
        _write_fixture(root, upgrade, wrong_selector=True)
        probe("signed-upgrade runner selecting the wrong class fails", check(root, "js") != 0, True)
        _write_fixture(root, upgrade)
        upgrade_source = root / "android/app/src/androidTest/java" / Path(*upgrade.class_name.split(".")).with_suffix(".java")
        full_upgrade_source = upgrade_source.read_text(encoding="utf-8")
        upgrade_source.write_text(
            full_upgrade_source.replace("public class", "// CI_JOURNEY_SUITE_JUSTIFIED: #2860 opt-in signed install only\npublic class"),
            encoding="utf-8",
        )
        probe("dispatched migration journey carrying an opt-in exclusion marker fails", check(root, "js") != 0, True)
        upgrade_source.write_text(full_upgrade_source, encoding="utf-8")

        smoke = next(lane for lane in LANES if lane.name == "smoke")
        smoke_source = root / "android/app/src/androidTest/java" / Path(*smoke.class_name.split(".")).with_suffix(".java")
        original_smoke_source = smoke_source.read_text(encoding="utf-8")
        smoke_source.write_text(
            original_smoke_source.replace(
                "\n}\n",
                '\n    private static final String DOC = """\n'
                '@Test public void fakeTextBlockMethod() {}\n""";\n}\n',
            ),
            encoding="utf-8",
        )
        probe("Java text-block @Test example cannot satisfy or break method contract", check(root, "auto") == 0, True)
        smoke_source.write_text(original_smoke_source, encoding="utf-8")

        # Added journey-shaped source without dispatch/justification must turn
        # the passing registry red.
        extra = root / "android/app/src/androidTest/java/com/example/ExtraDockerTest.java"
        extra.parent.mkdir(parents=True, exist_ok=True)
        extra.write_text(
            "package com.example;\npublic class ExtraDockerTest { @Test public void run() {} }\n",
            encoding="utf-8",
        )
        probe("unjustified undispatched Docker journey fails", check(root, "js") != 0, True)
        extra.write_text(
            "package com.example;\n// CI_JOURNEY_SUITE_JUSTIFIED: #2860 opt-in signed-upgrade fixture requires a prior signed install\n"
            "public class ExtraDockerTest { @Test public void run() {} }\n",
            encoding="utf-8",
        )
        probe("issue-backed opt-in journey justification passes", check(root, "js") == 0, True)
        extra.write_text(
            "package com.example;\n// CI_JOURNEY_SUITE_JUSTIFIED: later\npublic class ExtraDockerTest { @Test public void run() {} }\n",
            encoding="utf-8",
        )
        probe("marker without issue-backed reason fails", check(root, "js") != 0, True)
        extra.write_text(
            'package com.example;\npublic class ExtraDockerTest {\n'
            '  private static final String DECOY = "CI_JOURNEY_SUITE_JUSTIFIED: #2860 signed install is isolated";\n'
            '  @Test public void run() {}\n}\n',
            encoding="utf-8",
        )
        probe("issue-backed marker embedded in a string is not an exemption", check(root, "js") != 0, True)
        extra.unlink()

        # Removing the exact smoke class selector or altering a result guard's
        # method list must fail before JUnit can report a vacuous green.
        _write_fixture(root, smoke, omit_selector=True)
        probe("missing packaged class selector fails", check(root, "js") != 0, True)
        _write_fixture(root, smoke)
        composer = next(lane for lane in LANES if lane.name == "composer-docker")
        _write_fixture(root, composer, wrong_selector=True)
        probe("wrong Android instrumentation class selector fails", check(root, "js") != 0, True)
        _write_fixture(root, composer, omit_selector=True)
        probe("missing Android instrumentation class selector fails", check(root, "js") != 0, True)
        _write_fixture(root, composer)
        vault = next(lane for lane in LANES if lane.name == "account-vault")
        _write_fixture(root, vault, omit_selector=True)
        probe("missing account-vault cold restart phase fails", check(root, "js") != 0, True)
        _write_fixture(root, vault)
        _write_fixture(root, smoke, omit_checker_method=True)
        probe("missing method in the exact result guard fails", check(root, "js") != 0, True)
        _write_fixture(root, smoke)

        implicit = root / "android/app/src/androidTest/java/com/example/support/LaunchSupport.java"
        implicit.parent.mkdir(parents=True, exist_ok=True)
        implicit.write_text("package com.example.support;\nclass LaunchSupport {\n  void go() {\n"
                            "    scenario = ActivityScenario.launch(MainActivity.class);\n  }\n}\n", encoding="utf-8")
        probe("a plain MainActivity launch (implicit shell) fails (#3158)", check(root, "js") != 0, True)
        implicit.write_text("package com.example.support;\nclass LaunchSupport {\n  void go() {\n"
                            "    scenario = ActivityScenario.launch(LegacyShellLaunch.intent());\n"
                            "    // ActivityScenario.launch(MainActivity.class) in a comment is not a launch\n  }\n}\n",
                            encoding="utf-8")
        probe("an explicit shell launch passes", check(root, "js") == 0, True)
        implicit.unlink()
        hotkeys = next(lane for lane in LANES if lane.name == "hotkeys-docker")
        hotkeys_runner = root / hotkeys.child_runner
        complete_hotkeys = hotkeys_runner.read_text(encoding="utf-8")
        hotkeys_runner.write_text(complete_hotkeys.replace("," + hotkeys.additional_classes[0][0], ""), encoding="utf-8")
        probe("hotkeys lane running the legacy J23 alone, without the shared-shell J30 dock, fails (#3158)",
              check(root, "js") != 0, True)
        hotkeys_runner.write_text(complete_hotkeys, encoding="utf-8")

        smoke_source.unlink()
        probe("missing required lane class fails instead of scanning zero", check(root, "js") != 0, True)
        for lane in LANES:
            source = root / "android/app/src/androidTest/java" / Path(*lane.class_name.split(".")).with_suffix(".java")
            source.unlink(missing_ok=True)
            for extra_name, _ in lane.additional_classes:
                (root / "android/app/src/androidTest/java" / Path(*extra_name.split(".")).with_suffix(".java")).unlink(missing_ok=True)
        probe("empty JS androidTest tree fails closed", check(root, "js") != 0, True)

    # Preserve and exercise the legacy main/stable behavior with a synthetic
    # app2 whole-suite root, then promote the external class by explicit reason.
    with tempfile.TemporaryDirectory(prefix="pocketshell-j1-app2-") as temporary:
        root = Path(temporary)
        (root / "app2").mkdir(parents=True, exist_ok=True)
        (root / "app2/build.gradle.kts").write_text("plugins {}\n", encoding="utf-8")
        suite = root / "scripts/ci-app2-journey-suite.sh"
        suite.parent.mkdir(parents=True, exist_ok=True)
        suite.write_text(
            'JOURNEY_TASK=":app2:connectedDebugAndroidTest"\n'
            'gradle_args() {\n  echo "$JOURNEY_TASK"\n}\n',
            encoding="utf-8",
        )
        inside = root / "app2/src/androidTest/java/com/example/LegacyDockerTest.kt"
        inside.parent.mkdir(parents=True, exist_ok=True)
        inside.write_text("package com.example\nclass LegacyDockerTest {}\n", encoding="utf-8")
        outside = root / "shared/core/src/androidTest/java/com/example/ExternalE2eTest.kt"
        outside.parent.mkdir(parents=True, exist_ok=True)
        outside.write_text("package com.example\nclass ExternalE2eTest {}\n", encoding="utf-8")
        probe("auto mode preserves app2 whole-suite behavior when app2 exists", check(root, "auto") != 0, True)
        outside.write_text(
            "package com.example\n// CI_JOURNEY_SUITE_JUSTIFIED: #2860 opt-in migration needs a signed previous install\n"
            "class ExternalE2eTest {}\n",
            encoding="utf-8",
        )
        probe("legacy app2 external journey passes with source justification", check(root, "auto") == 0, True)
        inside.unlink()
        probe("legacy app2 empty wholesale root fails closed", check(root, "auto") != 0, True)

    print(f"J1 dispatch self-test: {checks - failures}/{checks} checks passed")
    return 1 if failures else 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo-root", type=Path, default=Path.cwd())
    parser.add_argument("--mode", choices=("auto", "js", "legacy"), default="auto")
    parser.add_argument("--machine", action="store_true", help="emit tab-separated findings for check-test-validity.sh")
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()
    if args.self_test:
        return self_test()
    return run_check(args.repo_root.resolve(), args.mode, args.machine)


if __name__ == "__main__":
    raise SystemExit(main())
