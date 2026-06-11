package jp.co.example.voicechat.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.isGranted
import com.google.accompanist.permissions.rememberPermissionState
import jp.co.example.voicechat.chat.VoiceChatViewModel
import jp.co.example.voicechat.chat.VoiceChatViewModel.Phase
import jp.co.example.voicechat.llm.LoadState

@OptIn(ExperimentalPermissionsApi::class)
@Composable
fun VoiceChatScreen(viewModel: VoiceChatViewModel) {
    val state by viewModel.state.collectAsState()
    val loadState by viewModel.loadState.collectAsState()
    val micPermission = rememberPermissionState(android.Manifest.permission.RECORD_AUDIO)
    val isModelReady = loadState is LoadState.Ready

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier.fillMaxSize().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // ヘッダ(タイトル + 状態 + 会話リセット)
            Box(modifier = Modifier.fillMaxWidth()) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.align(Alignment.Center)
                ) {
                    Text(
                        text = "Gemma 4 Voice",
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (loadState is LoadState.Loading) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp
                            )
                        }
                        Text(
                            text = statusLabel(loadState, state.phase, micPermission.status.isGranted),
                            fontSize = 14.sp,
                            color = if (loadState is LoadState.Failed)
                                MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                IconButton(
                    onClick = { viewModel.resetConversation() },
                    enabled = isModelReady && state.phase == Phase.IDLE,
                    modifier = Modifier.align(Alignment.CenterEnd)
                ) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = "新しい会話",
                        tint = if (isModelReady && state.phase == Phase.IDLE)
                            MaterialTheme.colorScheme.onSurfaceVariant
                        else Color.Gray
                    )
                }
            }

            // 応答表示カード
            Card(
                modifier = Modifier.fillMaxWidth().weight(1f).padding(vertical = 24.dp)
            ) {
                Box(modifier = Modifier.fillMaxSize().padding(16.dp)) {
                    val displayText = when {
                        state.phase == Phase.RECORDING -> "🎙 聞き取り中…(離すと送信)"
                        state.partialAnswer.isNotEmpty() -> state.partialAnswer
                        state.phase == Phase.PROCESSING -> "考え中…"
                        else -> "マイクボタンを押しながら話してください。離すと応答します。"
                    }
                    Text(text = displayText, fontSize = 16.sp)
                    state.errorMessage?.let { msg ->
                        Text(
                            text = "エラー: $msg",
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.align(Alignment.BottomStart)
                        )
                    }
                }
            }

            // マイクボタン (Push-to-talk)
            MicButton(
                phase = state.phase,
                enabled = isModelReady,
                hasMicPermission = micPermission.status.isGranted,
                onRequestPermission = { micPermission.launchPermissionRequest() },
                onPressStart = { viewModel.startTalking() },
                onPressEnd = { viewModel.stopTalking() }
            )

            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun MicButton(
    phase: Phase,
    enabled: Boolean,
    hasMicPermission: Boolean,
    onRequestPermission: () -> Unit,
    onPressStart: () -> Unit,
    onPressEnd: () -> Unit
) {
    val color = when (phase) {
        Phase.RECORDING -> Color(0xFFD85A30)   // coral
        Phase.PROCESSING -> Color(0xFF7F77DD)  // purple
        Phase.SPEAKING -> Color(0xFF1D9E75)    // teal
        Phase.IDLE -> MaterialTheme.colorScheme.primary
    }

    // phase 自体を key にすると押下中の RECORDING 遷移で pointerInput がリセットされ、
    // tryAwaitRelease() が即キャンセルされてしまう。ジェスチャ受付可否のみを key にする。
    val gestureBlocked = phase == Phase.PROCESSING || phase == Phase.SPEAKING
    Box(
        modifier = Modifier
            .size(96.dp)
            .clip(CircleShape)
            .background(if (enabled) color else Color.Gray)
            .pointerInput(enabled, hasMicPermission, gestureBlocked) {
                if (gestureBlocked) return@pointerInput
                if (!enabled && hasMicPermission) return@pointerInput
                detectTapGestures(
                    onPress = {
                        if (!hasMicPermission) {
                            onRequestPermission()
                            return@detectTapGestures
                        }
                        onPressStart()
                        try {
                            tryAwaitRelease()
                        } finally {
                            onPressEnd()
                        }
                    }
                )
            },
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = Icons.Default.Mic,
            contentDescription = "Talk",
            tint = Color.White,
            modifier = Modifier.size(40.dp)
        )
    }
}

private fun phaseLabel(phase: Phase): String = when (phase) {
    Phase.IDLE -> "待機中"
    Phase.RECORDING -> "聞き取り中..."
    Phase.PROCESSING -> "考え中..."
    Phase.SPEAKING -> "応答中..."
}

private fun statusLabel(
    loadState: LoadState,
    phase: Phase,
    hasMicPermission: Boolean
): String = when (loadState) {
    LoadState.NotLoaded -> "起動準備中..."
    LoadState.Loading -> "モデル読み込み中..."
    is LoadState.Failed -> "読み込み失敗: ${loadState.message}"
    is LoadState.Ready ->
        if (!hasMicPermission) "マイクをタップして権限を許可してください"
        else "${phaseLabel(phase)} · ${loadState.backend.name}"
}
