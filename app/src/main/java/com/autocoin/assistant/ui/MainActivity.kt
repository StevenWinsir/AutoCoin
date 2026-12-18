package com.autocoin.assistant.ui

import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext

class MainActivity : ComponentActivity() {
    private val openRange = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        openRange.value = intent?.getBooleanExtra(EXTRA_OPEN_RANGE, false) == true
        setContent { AppTheme { AppRoot(openRange) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_OPEN_RANGE, false)) openRange.value = true
    }

    companion object {
        /** adb 可用：am start -n com.autocoin.assistant/.ui.MainActivity --ez open_range true */
        const val EXTRA_OPEN_RANGE = "open_range"
    }
}

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    val ctx = LocalContext.current
    val scheme = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) dynamicLightColorScheme(ctx) else lightColorScheme()
    MaterialTheme(colorScheme = scheme, content = content)
}

@Composable
private fun AppRoot(openRange: MutableState<Boolean>) {
    if (openRange.value) {
        TapRangeScreen(onClose = { openRange.value = false })
    } else {
        var tab by rememberSaveable { mutableIntStateOf(0) }
        val tabs = listOf("运行" to "▶", "配置" to "⚙", "日志" to "☰")
        Scaffold(
            bottomBar = {
                NavigationBar {
                    tabs.forEachIndexed { i, (label, icon) ->
                        NavigationBarItem(
                            selected = tab == i,
                            onClick = { tab = i },
                            icon = { Text(icon) },
                            label = { Text(label) },
                        )
                    }
                }
            },
        ) { pad ->
            Box(Modifier.padding(pad).fillMaxSize()) {
                when (tab) {
                    0 -> RunScreen(onOpenRange = { openRange.value = true })
                    1 -> ConfigScreen()
                    else -> LogScreen()
                }
            }
        }
    }
}
