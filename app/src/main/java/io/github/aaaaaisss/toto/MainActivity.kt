package io.github.aaaaaisss.toto

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import io.github.aaaaaisss.toto.feature.browser.BrowserScreen
import io.github.aaaaaisss.toto.feature.browser.BrowserViewModel
import io.github.aaaaaisss.toto.web.WebViewPool

/**
 * 薄いActivity。結線のみを行い、状態やロジックは持たない（docs/DESIGN.md 原則1）。
 * 状態の所有者は [BrowserViewModel]、WebViewの保持者は [WebViewPool]。
 */
class MainActivity : ComponentActivity() {

    private val viewModel: BrowserViewModel by viewModels {
        BrowserViewModel.factory(this)
    }

    private lateinit var pool: WebViewPool

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pool = WebViewPool(this, viewModel)
        handleViewIntent(intent)
        setContent {
            val state by viewModel.state.collectAsState()
            val darkTheme = state.settings.darkMode || isSystemInDarkTheme()
            MaterialTheme(
                colorScheme = if (darkTheme) darkColorScheme() else lightColorScheme(),
            ) {
                Surface {
                    BrowserScreen(viewModel = viewModel, pool = pool)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleViewIntent(intent)
    }

    override fun onDestroy() {
        if (::pool.isInitialized) pool.destroyAll()
        super.onDestroy()
    }

    private fun handleViewIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        val url = intent.dataString ?: return
        viewModel.openExternalUrl(url)
    }
}
