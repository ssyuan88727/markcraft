package com.markcraft

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.navigation.compose.rememberNavController
import com.markcraft.core.ui.theme.MarkCraftTheme
import com.markcraft.navigation.MarkCraftApp
import com.markcraft.navigation.TopLevelDestination
import com.markcraft.navigation.extractDeepLinkDestination
import com.markcraft.navigation.extractPairDeepLinkUri
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    private var pendingDeepLinkDestination by mutableStateOf<TopLevelDestination?>(null)
    private var pendingPairDeepLinkUri by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        consumeDeepLinkFromIntent(intent)

        setContent {
            MarkCraftTheme {
                val navController = rememberNavController()
                MarkCraftApp(
                    navController = navController,
                    pendingDeepLinkDestination = pendingDeepLinkDestination,
                    onDeepLinkConsumed = { pendingDeepLinkDestination = null },
                    pendingPairDeepLinkUri = pendingPairDeepLinkUri,
                    onPairDeepLinkConsumed = { pendingPairDeepLinkUri = null },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumeDeepLinkFromIntent(intent)
    }

    private fun consumeDeepLinkFromIntent(intent: Intent?) {
        val pairUri = extractPairDeepLinkUri(intent)
        if (pairUri != null) {
            pendingPairDeepLinkUri = pairUri
            intent?.data = null
            return
        }
        val target = extractDeepLinkDestination(intent) ?: return
        pendingDeepLinkDestination = target
        // Clear deep link payload once consumed so configuration changes or task resumes
        // do not re-trigger navigation or wipe other tab states.
        intent?.data = null
    }
}
