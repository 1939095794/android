package com.x8bit.bitwarden.ui.platform.feature.settings

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bitwarden.ui.platform.base.util.EventsEffect
import com.bitwarden.ui.platform.base.util.standardHorizontalMargin
import com.bitwarden.ui.platform.base.util.toListItemCardStyle
import com.bitwarden.ui.platform.components.appbar.BitwardenMediumTopAppBar
import com.bitwarden.ui.platform.components.appbar.NavigationIcon
import com.bitwarden.ui.platform.components.button.model.BitwardenButtonData
import com.bitwarden.ui.platform.components.card.BitwardenActionCard
import com.bitwarden.ui.platform.components.dialog.BitwardenLoadingDialog
import com.bitwarden.ui.platform.components.dialog.BitwardenTwoButtonDialog
import com.bitwarden.ui.platform.components.icon.model.IconData
import com.bitwarden.ui.platform.components.row.BitwardenPushRow
import com.bitwarden.ui.platform.components.scaffold.BitwardenScaffold
import com.bitwarden.ui.platform.components.util.rememberVectorPainter
import com.bitwarden.ui.platform.composition.LocalIntentManager
import com.bitwarden.ui.platform.manager.IntentManager
import com.bitwarden.ui.platform.resource.BitwardenDrawable
import com.bitwarden.ui.platform.resource.BitwardenString
import com.bitwarden.ui.platform.theme.BitwardenTheme
import com.bitwarden.ui.util.asText

/**
 * Displays the settings screen.
 */
@Suppress("LongMethod")
@Composable
fun SettingsScreen(
    onNavigateBack: () -> Unit,
    onNavigateToAbout: () -> Unit,
    onNavigateToAccountSecurity: () -> Unit,
    onNavigateToAppearance: () -> Unit,
    onNavigateToAutoFill: () -> Unit,
    onNavigateToOther: () -> Unit,
    onNavigateToVault: () -> Unit,
    onNavigateToPlan: () -> Unit,
    onNavigateToSystemCredentials: () -> Unit,
    viewModel: SettingsViewModel,
    intentManager: IntentManager = LocalIntentManager.current,
) {
    val state by viewModel.stateFlow.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val installPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) {
        viewModel.trySendAction(SettingsAction.InstallPermissionResultReceive)
    }
    EventsEffect(viewModel = viewModel) { event ->
        when (event) {
            SettingsEvent.NavigateToInstallPermissionSettings -> {
                val intent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}"),
                )
                installPermissionLauncher.launch(intent)
            }

            SettingsEvent.NavigateBack -> onNavigateBack()
            SettingsEvent.NavigateAbout -> onNavigateToAbout()
            SettingsEvent.NavigateAccountSecurity -> onNavigateToAccountSecurity()
            SettingsEvent.NavigateAppearance -> onNavigateToAppearance()
            SettingsEvent.NavigateAutoFill -> onNavigateToAutoFill()
            SettingsEvent.NavigateOther -> onNavigateToOther()
            SettingsEvent.NavigateVault -> onNavigateToVault()
            SettingsEvent.NavigateAccountSecurityShortcut -> onNavigateToAccountSecurity()
            SettingsEvent.NavigatePlan -> onNavigateToPlan()
            SettingsEvent.NavigateSystemCredentials -> onNavigateToSystemCredentials()
            is SettingsEvent.NavigateToUrl -> intentManager.launchUri(event.url.toUri())
        }
    }

    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior(rememberTopAppBarState())
    BitwardenScaffold(
        topBar = {
            BitwardenMediumTopAppBar(
                title = stringResource(id = BitwardenString.settings),
                scrollBehavior = scrollBehavior,
                navigationIcon = if (state.shouldShowCloseButton) {
                    NavigationIcon(
                        navigationIcon = rememberVectorPainter(id = BitwardenDrawable.ic_close),
                        navigationIconContentDescription = stringResource(
                            id = BitwardenString.close,
                        ),
                        onNavigationIconClick = {
                            viewModel.trySendAction(SettingsAction.CloseClick)
                        },
                    )
                } else {
                    null
                },
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(state = rememberScrollState()),
        ) {
            Spacer(modifier = Modifier.height(height = 12.dp))
            if (state.shouldShowUpgradedToPremiumCard) {
                BitwardenActionCard(
                    cardTitle = stringResource(id = BitwardenString.upgraded_to_premium),
                    cardSubtitle = stringResource(
                        id = BitwardenString.you_now_have_access_to_all_advanced_security_features,
                    ),
                    actionButton = BitwardenButtonData(
                        label = BitwardenString.learn_more.asText(),
                        onClick = {
                            viewModel.trySendAction(SettingsAction.UpgradedToPremiumCardClick)
                        },
                        isExternalLink = true,
                    ),
                    leadingContent = {
                        Icon(
                            painter = rememberVectorPainter(id = BitwardenDrawable.ic_star),
                            contentDescription = null,
                            tint = BitwardenTheme.colorScheme.icon.secondary,
                        )
                    },
                    onDismissClick = {
                        viewModel.trySendAction(SettingsAction.UpgradedToPremiumCardDismiss)
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .standardHorizontalMargin(),
                )
                Spacer(modifier = Modifier.height(height = 12.dp))
            }
            state.settingRows.forEachIndexed { index, settingEntry ->
                BitwardenPushRow(
                    text = settingEntry.text(),
                    onClick = {
                        viewModel.trySendAction(SettingsAction.SettingsClick(settingEntry))
                    },
                    notificationCount = state.notificationBadgeCountMap.getOrDefault(
                        key = settingEntry,
                        defaultValue = 0,
                    ),
                    cardStyle = state.settingRows.toListItemCardStyle(
                        index = index,
                        // Start padding, plus icon, plus spacing between text.
                        dividerPadding = 48.dp,
                    ),
                    leadingIcon = IconData.Local(iconRes = settingEntry.vectorIconRes),
                    modifier = Modifier
                        .testTag(tag = settingEntry.testTag)
                        .standardHorizontalMargin()
                        .fillMaxWidth(),
                )
            }
            Spacer(modifier = Modifier.height(height = 16.dp))
            Spacer(modifier = Modifier.navigationBarsPadding())
        }
    }

    state.updateInfo?.let { info ->
        BitwardenTwoButtonDialog(
            title = stringResource(id = BitwardenString.webdav_update_available),
            message = stringResource(
                id = BitwardenString.webdav_update_message,
                info.versionName,
                info.notes,
            ),
            confirmButtonText = stringResource(id = BitwardenString.webdav_update_now),
            dismissButtonText = stringResource(id = BitwardenString.cancel),
            onConfirmClick = {
                viewModel.trySendAction(SettingsAction.ConfirmUpdateClick)
            },
            onDismissClick = {
                viewModel.trySendAction(SettingsAction.DismissUpdateDialogClick)
            },
            onDismissRequest = {
                viewModel.trySendAction(SettingsAction.DismissUpdateDialogClick)
            },
        )
    }

    if (state.isCheckingForUpdate) {
        BitwardenLoadingDialog(
            text = stringResource(id = BitwardenString.webdav_checking_for_update),
        )
    }

    if (state.isDownloading) {
        val percent = state.downloadProgress?.percent ?: 0
        AlertDialog(
            onDismissRequest = {},
            confirmButton = {},
            title = {
                Text(
                    text = stringResource(id = BitwardenString.webdav_downloading_update),
                    style = BitwardenTheme.typography.headlineSmall,
                    color = BitwardenTheme.colorScheme.text.primary,
                )
            },
            text = {
                Column {
                    Text(
                        text = stringResource(
                            id = BitwardenString.webdav_download_progress,
                            percent,
                        ),
                        style = BitwardenTheme.typography.bodyMedium,
                        color = BitwardenTheme.colorScheme.text.primary,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    LinearProgressIndicator(
                        progress = { percent / 100f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            shape = BitwardenTheme.shapes.dialog,
            containerColor = BitwardenTheme.colorScheme.background.primary,
            titleContentColor = BitwardenTheme.colorScheme.text.primary,
            textContentColor = BitwardenTheme.colorScheme.text.primary,
        )
    }
}
