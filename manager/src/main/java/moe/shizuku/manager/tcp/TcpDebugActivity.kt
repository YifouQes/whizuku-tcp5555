package moe.shizuku.manager.tcp

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.ExperimentalWearFoundationApi
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScrollIndicator
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SwitchButton
import androidx.wear.compose.material3.Text
import moe.shizuku.manager.AppConfig
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppActivity
import moe.shizuku.manager.ktx.defaultRotaryBehavior
import moe.shizuku.manager.ktx.rotarySafeBehavior
import moe.shizuku.manager.ui.theme.WearAppTheme

/**
 * Focused, rotary-friendly Wear screen for Whizuku's fixed-port ADB mode.
 * All controls are reachable with one thumb and remain visible on round
 * displays thanks to the same padded TransformingLazyColumn used elsewhere.
 */
class TcpDebugActivity : AppActivity() {
    private val viewModel: TcpDebugViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val state by viewModel.state.collectAsState()
            TcpDebugScreen(state, viewModel)
        }
    }

    override fun onStart() {
        super.onStart()
        viewModel.startMonitoring()
    }

    override fun onStop() {
        viewModel.stopMonitoring()
        super.onStop()
    }

    @OptIn(ExperimentalWearFoundationApi::class)
    @Composable
    private fun TcpDebugScreen(
        state: TcpDebugUiState,
        viewModel: TcpDebugViewModel,
    ) {
        val scrollState = rememberTransformingLazyColumnState()
        val focusRequester = remember { FocusRequester() }

        WearAppTheme {
            AppScaffold {
                ScreenScaffold(
                    scrollState = scrollState,
                    scrollIndicator = { ScrollIndicator(scrollState) },
                    modifier = Modifier.fillMaxSize()
                ) {
                    TransformingLazyColumn(
                        state = scrollState,
                        modifier = Modifier
                            .fillMaxSize()
                            .focusRequester(focusRequester),
                        rotaryScrollableBehavior = if (AppConfig.isMiWatch5Mode) {
                            rotarySafeBehavior(scrollState)
                        } else {
                            defaultRotaryBehavior(scrollState)
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 48.dp)
                    ) {
                        item {
                            ListHeader {
                                Text(
                                    text = stringResource(R.string.tcp_debug_title),
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.fillMaxWidth(),
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }

                        item {
                            TcpStatusCard(
                                state = state,
                                onClick = viewModel::refresh
                            )
                        }

                        item {
                            SwitchButton(
                                checked = state.enabled,
                                onCheckedChange = viewModel::setEnabled,
                                label = { Text(stringResource(R.string.tcp_mode_switch)) },
                                secondaryLabel = { Text(stringResource(R.string.tcp_mode_switch_summary)) },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }

                        state.notice?.let { notice ->
                            item {
                                Text(
                                    text = stringResource(notice.messageRes()),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = when (notice) {
                                        TcpNotice.BOUND,
                                        TcpNotice.ALREADY_BOUND -> MaterialTheme.colorScheme.primary
                                        TcpNotice.NO_ADB_SOURCE,
                                        TcpNotice.BIND_FAILED,
                                        TcpNotice.KEY_UNAVAILABLE -> MaterialTheme.colorScheme.error
                                    },
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 8.dp, vertical = 6.dp)
                                )
                            }
                        }

                        item {
                            val serviceText = when {
                                !state.serviceRunning -> R.string.tcp_service_stopped
                                state.serviceUid == 0 -> R.string.tcp_service_root
                                else -> R.string.tcp_service_adb
                            }
                            Text(
                                text = stringResource(serviceText),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 6.dp)
                            )
                        }

                        item {
                            Text(
                                text = stringResource(
                                    if (state.enabled) R.string.tcp_hint_enabled else R.string.tcp_hint_disabled
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 4.dp)
                            )
                        }
                    }

                    LaunchedEffect(Unit) {
                        focusRequester.requestFocus()
                    }
                }
            }
        }
    }

    @Composable
    private fun TcpStatusCard(
        state: TcpDebugUiState,
        onClick: () -> Unit,
    ) {
        val titleRes: Int
        val summaryRes: Int
        when {
            state.busy -> {
                titleRes = R.string.tcp_status_binding_title
                summaryRes = R.string.tcp_status_binding_summary
            }
            state.portOpen -> {
                titleRes = R.string.tcp_status_bound_title
                summaryRes = if (state.enabled) {
                    R.string.tcp_status_bound_summary
                } else {
                    R.string.tcp_status_bound_off_summary
                }
            }
            state.enabled -> {
                titleRes = R.string.tcp_status_not_bound_title
                summaryRes = R.string.tcp_status_not_bound_summary
            }
            else -> {
                titleRes = R.string.tcp_status_off_title
                summaryRes = R.string.tcp_status_off_summary
            }
        }

        Card(
            onClick = onClick,
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp),
            shape = RoundedCornerShape(28.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_baseline_link_24),
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                    tint = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = stringResource(titleRes),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = stringResource(summaryRes),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
            }
        }
    }

    private fun TcpNotice.messageRes(): Int = when (this) {
        TcpNotice.BOUND -> R.string.tcp_notice_bound
        TcpNotice.ALREADY_BOUND -> R.string.tcp_notice_already_bound
        TcpNotice.NO_ADB_SOURCE -> R.string.tcp_notice_no_source
        TcpNotice.BIND_FAILED -> R.string.tcp_notice_failed
        TcpNotice.KEY_UNAVAILABLE -> R.string.tcp_notice_key_unavailable
    }
}
