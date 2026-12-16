package com.x8bit.bitwarden.ui.platform.feature.settings.systemcredentials

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.bitwarden.ui.platform.base.util.EventsEffect
import com.bitwarden.ui.platform.base.util.mirrorIfRtl
import com.bitwarden.ui.platform.base.util.standardHorizontalMargin
import com.bitwarden.ui.platform.components.appbar.BitwardenTopAppBar
import com.bitwarden.ui.platform.components.model.CardStyle
import com.bitwarden.ui.platform.components.row.BitwardenTextRow
import com.bitwarden.ui.platform.components.scaffold.BitwardenScaffold
import com.bitwarden.ui.platform.components.util.rememberVectorPainter
import com.bitwarden.ui.platform.resource.BitwardenDrawable
import com.bitwarden.ui.platform.resource.BitwardenString
import com.bitwarden.ui.platform.theme.BitwardenTheme

/**
 * Top level composable for the system credentials help screen.
 */
@Suppress("LongMethod")
@Composable
fun SystemCredentialsScreen(
    onNavigateBack: () -> Unit,
    viewModel: SystemCredentialsViewModel = hiltViewModel(),
) {
    EventsEffect(viewModel = viewModel) { event ->
        when (event) {
            SystemCredentialsEvent.NavigateBack -> onNavigateBack()
        }
    }

    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior(rememberTopAppBarState())
    BitwardenScaffold(
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            BitwardenTopAppBar(
                title = stringResource(BitwardenString.system_credentials_title),
                scrollBehavior = scrollBehavior,
                navigationIcon = rememberVectorPainter(id = BitwardenDrawable.ic_back),
                navigationIconContentDescription = stringResource(id = BitwardenString.back),
                onNavigationIconClick = remember {
                    { viewModel.trySendAction(SystemCredentialsAction.BackClick) }
                },
            )
        },
    ) {
        SystemCredentialsContent(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(state = rememberScrollState()),
            onEnableClick = {
                viewModel.trySendAction(
                    SystemCredentialsAction.CopyClick(SystemCredentialsCommand.ENABLE),
                )
            },
            onResetClick = {
                viewModel.trySendAction(
                    SystemCredentialsAction.CopyClick(SystemCredentialsCommand.RESET),
                )
            },
            onEnableHeiyuClick = {
                viewModel.trySendAction(
                    SystemCredentialsAction.CopyClick(SystemCredentialsCommand.ENABLE_HEIYU),
                )
            },
            onResetHeiyuClick = {
                viewModel.trySendAction(
                    SystemCredentialsAction.CopyClick(SystemCredentialsCommand.RESET_HEIYU),
                )
            },
        )
    }
}

@Suppress("LongMethod")
@Composable
private fun SystemCredentialsContent(
    onEnableClick: () -> Unit,
    onResetClick: () -> Unit,
    onEnableHeiyuClick: () -> Unit,
    onResetHeiyuClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier) {
        Spacer(modifier = Modifier.height(16.dp))
        Text(
            text = stringResource(BitwardenString.system_credentials_intro),
            style = BitwardenTheme.typography.bodyMedium,
            color = BitwardenTheme.colorScheme.text.primary,
            modifier = Modifier
                .fillMaxWidth()
                .standardHorizontalMargin(),
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = stringResource(BitwardenString.system_credentials_steps),
            style = BitwardenTheme.typography.bodyMedium,
            color = BitwardenTheme.colorScheme.text.primary,
            modifier = Modifier
                .fillMaxWidth()
                .standardHorizontalMargin(),
        )

        Spacer(modifier = Modifier.height(16.dp))
        Text(
            text = stringResource(BitwardenString.system_credentials_enable_label),
            style = BitwardenTheme.typography.titleSmall,
            color = BitwardenTheme.colorScheme.text.primary,
            modifier = Modifier
                .fillMaxWidth()
                .standardHorizontalMargin(),
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = SystemCredentialsCommand.ENABLE.command,
            style = BitwardenTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            color = BitwardenTheme.colorScheme.text.secondary,
            modifier = Modifier
                .fillMaxWidth()
                .standardHorizontalMargin(),
        )
        Spacer(modifier = Modifier.height(4.dp))
        CopyCommandRow(
            testTag = "CopySystemCredentialsEnableCommand",
            onClick = onEnableClick,
            modifier = Modifier
                .fillMaxWidth()
                .standardHorizontalMargin(),
        )

        Spacer(modifier = Modifier.height(24.dp))
        Text(
            text = stringResource(BitwardenString.system_credentials_reset_label),
            style = BitwardenTheme.typography.titleSmall,
            color = BitwardenTheme.colorScheme.text.primary,
            modifier = Modifier
                .fillMaxWidth()
                .standardHorizontalMargin(),
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = stringResource(BitwardenString.system_credentials_reset_hint),
            style = BitwardenTheme.typography.bodyMedium,
            color = BitwardenTheme.colorScheme.text.primary,
            modifier = Modifier
                .fillMaxWidth()
                .standardHorizontalMargin(),
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = SystemCredentialsCommand.RESET.command,
            style = BitwardenTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            color = BitwardenTheme.colorScheme.text.secondary,
            modifier = Modifier
                .fillMaxWidth()
                .standardHorizontalMargin(),
        )
        Spacer(modifier = Modifier.height(4.dp))
        CopyCommandRow(
            testTag = "CopySystemCredentialsResetCommand",
            onClick = onResetClick,
            modifier = Modifier
                .fillMaxWidth()
                .standardHorizontalMargin(),
        )

        // 黑域（Brevent）执行指令版本：无需电脑，直接在手机端黑域 App 的"执行指令"里粘贴运行。
        Spacer(modifier = Modifier.height(24.dp))
        Text(
            text = stringResource(BitwardenString.system_credentials_heiyu_enable_label),
            style = BitwardenTheme.typography.titleSmall,
            color = BitwardenTheme.colorScheme.text.primary,
            modifier = Modifier
                .fillMaxWidth()
                .standardHorizontalMargin(),
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = stringResource(BitwardenString.system_credentials_heiyu_hint),
            style = BitwardenTheme.typography.bodyMedium,
            color = BitwardenTheme.colorScheme.text.primary,
            modifier = Modifier
                .fillMaxWidth()
                .standardHorizontalMargin(),
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = SystemCredentialsCommand.ENABLE_HEIYU.command,
            style = BitwardenTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            color = BitwardenTheme.colorScheme.text.secondary,
            modifier = Modifier
                .fillMaxWidth()
                .standardHorizontalMargin(),
        )
        Spacer(modifier = Modifier.height(4.dp))
        CopyCommandRow(
            testTag = "CopySystemCredentialsEnableHeiyuCommand",
            onClick = onEnableHeiyuClick,
            modifier = Modifier
                .fillMaxWidth()
                .standardHorizontalMargin(),
        )

        Spacer(modifier = Modifier.height(24.dp))
        Text(
            text = stringResource(BitwardenString.system_credentials_heiyu_reset_label),
            style = BitwardenTheme.typography.titleSmall,
            color = BitwardenTheme.colorScheme.text.primary,
            modifier = Modifier
                .fillMaxWidth()
                .standardHorizontalMargin(),
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = SystemCredentialsCommand.RESET_HEIYU.command,
            style = BitwardenTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            color = BitwardenTheme.colorScheme.text.secondary,
            modifier = Modifier
                .fillMaxWidth()
                .standardHorizontalMargin(),
        )
        Spacer(modifier = Modifier.height(4.dp))
        CopyCommandRow(
            testTag = "CopySystemCredentialsResetHeiyuCommand",
            onClick = onResetHeiyuClick,
            modifier = Modifier
                .fillMaxWidth()
                .standardHorizontalMargin(),
        )

        Spacer(modifier = Modifier.height(height = 16.dp))
        Spacer(modifier = Modifier.navigationBarsPadding())
    }
}

@Composable
private fun CopyCommandRow(
    testTag: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BitwardenTextRow(
        text = stringResource(BitwardenString.copy),
        onClick = onClick,
        withDivider = false,
        cardStyle = CardStyle.Bottom,
        modifier = modifier.testTag(testTag),
    ) {
        Icon(
            painter = rememberVectorPainter(id = BitwardenDrawable.ic_copy),
            contentDescription = stringResource(id = BitwardenString.copy),
            tint = BitwardenTheme.colorScheme.icon.primary,
            modifier = Modifier.mirrorIfRtl(),
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun SystemCredentialsScreenContentPreview() {
    BitwardenTheme {
        Column(modifier = Modifier.fillMaxSize()) {
            Text(text = "System credentials preview")
        }
    }
}
