package jp.co.example.voicechat

import android.app.Application
import jp.co.example.voicechat.di.AppContainer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 起動時に AppContainer を構築し、モデルロード(10〜30 秒)を先回りする。
 * 初回推論の遅延をユーザに見せないため。
 */
class VoiceChatApplication : Application() {

    lateinit var container: AppContainer
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        // TTS は AppContainer 構築時(メインスレッド)に初期化済み。モデルロードのみ非同期
        appScope.launch { container.engine.warmUp() }
    }
}
