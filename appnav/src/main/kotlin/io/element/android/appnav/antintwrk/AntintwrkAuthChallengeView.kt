/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package io.element.android.appnav.antintwrk

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import io.element.android.appnav.R
import io.element.android.compound.theme.ElementTheme
import io.element.android.libraries.designsystem.preview.ElementPreview
import io.element.android.libraries.designsystem.preview.PreviewsDayNight
import io.element.android.libraries.designsystem.theme.components.CircularProgressIndicator
import io.element.android.libraries.designsystem.theme.components.Text
import io.element.android.libraries.designsystem.theme.components.TextButton

@Composable
internal fun AntintwrkAuthChallengeView(
    stage: AntintwrkAuthStage,
    code: String,
    busy: Boolean,
    failed: Boolean,
    onCode: (String) -> Unit,
    onConfirm: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    deviceConfirmation: AntintwrkDeviceConfirmation? = null,
    onDeviceMethod: (AntintwrkDeviceMethod) -> Unit = {},
    onCheckApproval: () -> Unit = {},
) = AntintwrkBrandTheme {
    val methods = deviceConfirmation.takeIf { stage == AntintwrkAuthStage.DEVICE }
    val comparisonCode = methods?.takeIf { it.approvedDevice && !it.emailPending }?.requestCode
    val needsInput = stage == AntintwrkAuthStage.TOTP || stage == AntintwrkAuthStage.DEVICE && (methods == null || methods.emailPending)
    val requiredDigits = if (stage == AntintwrkAuthStage.DEVICE && methods == null) 4 else 6
    BackHandler { if (!busy) onBack() }
    AntintwrkAuthBackdrop(modifier) {
        Column(
            Modifier.align(Alignment.TopCenter).widthIn(max = 480.dp).fillMaxSize().safeDrawingPadding().imePadding()
                .verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            AntintwrkBrandMark(56.dp, Modifier.align(Alignment.CenterHorizontally))
            AntintwrkWordmark(Modifier.align(Alignment.CenterHorizontally))
            Text(stringResource(
                when (stage) {
                    AntintwrkAuthStage.DEVICE -> if (needsInput) R.string.screen_ant_auth_device else R.string.screen_ant_auth_confirm_device
                    AntintwrkAuthStage.TOTP -> R.string.screen_ant_auth_totp
                    else -> R.string.screen_ant_auth_setup
                }
            ), modifier = Modifier.fillMaxWidth(), style = ElementTheme.typography.fontHeadingMdBold, textAlign = TextAlign.Center)
            if (comparisonCode != null) {
                Text(stringResource(R.string.screen_ant_auth_device_instructions), modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
                Text(
                    comparisonCode,
                    modifier = Modifier.fillMaxWidth(),
                    style = ElementTheme.typography.fontHeadingMdBold.copy(textDirection = TextDirection.Ltr),
                    textAlign = TextAlign.Center,
                )
                AntintwrkPrimaryButton(stringResource(R.string.screen_ant_auth_check_device), onCheckApproval, enabled = !busy)
            }
            if (needsInput) {
                AntintwrkTextField(
                    code,
                    onCode,
                    modifier = Modifier.fillMaxWidth(),
                    label = stringResource(R.string.screen_ant_auth_code),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword)
                )
                AntintwrkPrimaryButton(stringResource(R.string.screen_antintwrk_continue), onConfirm, enabled = !busy && code.length == requiredDigits)
            }
            if (methods != null) {
                if (methods.approvedDevice && comparisonCode == null) {
                    TextButton(stringResource(R.string.screen_ant_auth_use_device), {
                        if (!busy) onDeviceMethod(AntintwrkDeviceMethod.APPROVED_DEVICE)
                    })
                }
                if (methods.email && !methods.emailPending) {
                    TextButton(stringResource(R.string.screen_ant_auth_use_email), {
                        if (!busy) onDeviceMethod(AntintwrkDeviceMethod.EMAIL)
                    })
                }
            }
            if (busy) CircularProgressIndicator()
            if (failed) Text(stringResource(R.string.screen_ant_auth_error), color = ElementTheme.colors.textCriticalPrimary)
            TextButton(stringResource(R.string.screen_antintwrk_back), { if (!busy) onBack() })
        }
    }
}

@PreviewsDayNight
@Composable
internal fun AntintwrkDeviceChallengePreview() = ElementPreview {
    AntintwrkAuthChallengeView(AntintwrkAuthStage.DEVICE, "", false, false, {}, {}, {})
}

@PreviewsDayNight
@Composable
internal fun AntintwrkApprovedDeviceChallengePreview() = ElementPreview {
    AntintwrkAuthChallengeView(
        AntintwrkAuthStage.DEVICE,
        "",
        false,
        false,
        {},
        {},
        {},
        deviceConfirmation = AntintwrkDeviceConfirmation(true, true, false, "12AB34CD"),
    )
}

@PreviewsDayNight
@Composable
internal fun AntintwrkTotpChallengePreview() = ElementPreview {
    AntintwrkAuthChallengeView(AntintwrkAuthStage.TOTP, "", false, true, {}, {}, {})
}

@PreviewsDayNight
@Composable
internal fun AntintwrkChallengeLoadingPreview() = ElementPreview {
    AntintwrkAuthChallengeView(AntintwrkAuthStage.TOTP, "", true, false, {}, {}, {})
}

@PreviewsDayNight
@Composable
internal fun AntintwrkChallengeSetupPreview() = ElementPreview {
    AntintwrkAuthChallengeView(AntintwrkAuthStage.SETUP_REQUIRED, "", false, false, {}, {}, {})
}
