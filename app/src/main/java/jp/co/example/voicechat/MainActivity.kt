package jp.co.example.voicechat

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.lifecycle.viewmodel.compose.viewModel
import jp.co.example.voicechat.chat.VoiceChatViewModel
import jp.co.example.voicechat.ui.VoiceChatScreen

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val factory = (application as VoiceChatApplication).container.viewModelFactory
        setContent {
            MaterialTheme {
                val vm: VoiceChatViewModel = viewModel(factory = factory)
                VoiceChatScreen(viewModel = vm)
            }
        }
    }
}
