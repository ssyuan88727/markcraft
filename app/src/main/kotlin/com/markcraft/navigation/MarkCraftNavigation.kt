package com.markcraft.navigation

import android.content.Intent
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Draw
import androidx.compose.material.icons.filled.TaskAlt
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.markcraft.core.common.constants.BatchConstants
import com.markcraft.core.common.constants.DesktopConstants
import com.markcraft.desktop.DesktopConnectionDialog
import com.markcraft.desktop.DesktopConnectionStatusBar
import com.markcraft.desktop.DesktopConnectionViewModel
import com.markcraft.feature.batchprogress.BATCH_PROGRESS_ROUTE
import com.markcraft.feature.batchprogress.BatchProgressRoute
import com.markcraft.feature.watermarkadd.WATERMARK_ADD_ROUTE
import com.markcraft.feature.watermarkadd.WatermarkAddRoute
import com.markcraft.feature.watermarkremove.WATERMARK_REMOVE_ROUTE
import com.markcraft.feature.watermarkremove.WatermarkRemoveRoute

enum class TopLevelDestination(
    val route: String,
    val label: String,
    val icon: ImageVector,
) {
    WATERMARK_REMOVE(
        route = WATERMARK_REMOVE_ROUTE,
        label = "去浮水印",
        icon = Icons.Filled.AutoFixHigh,
    ),
    WATERMARK_ADD(
        route = WATERMARK_ADD_ROUTE,
        label = "上浮水印",
        icon = Icons.Filled.Draw,
    ),
    BATCH_PROGRESS(
        route = BATCH_PROGRESS_ROUTE,
        label = "任務進度",
        icon = Icons.Filled.TaskAlt,
    ),
}

/**
 * Shared top-level tab navigation helper preserving per-tab back stacks and state.
 */
fun NavHostController.navigateToTopLevelDestination(destination: TopLevelDestination) {
    navigate(destination.route) {
        popUpTo(graph.findStartDestination().id) {
            saveState = true
        }
        launchSingleTop = true
        restoreState = true
    }
}

/**
 * Resolves a notification deep link Intent into its target [TopLevelDestination], if any.
 */
fun extractDeepLinkDestination(intent: Intent?): TopLevelDestination? {
    if (intent?.action != Intent.ACTION_VIEW) return null
    val uri = intent.data ?: return null
    return if (
        uri.scheme == BatchConstants.DEEP_LINK_SCHEME &&
        uri.host == BatchConstants.DEEP_LINK_BATCH_PROGRESS_HOST
    ) {
        TopLevelDestination.BATCH_PROGRESS
    } else {
        null
    }
}

fun extractPairDeepLinkUri(intent: Intent?): String? {
    if (intent?.action != Intent.ACTION_VIEW) return null
    val uri = intent.data ?: return null
    return if (
        uri.scheme.equals(DesktopConstants.PAIR_DEEP_LINK_SCHEME, ignoreCase = true) &&
        uri.host.equals(DesktopConstants.PAIR_DEEP_LINK_HOST, ignoreCase = true)
    ) {
        uri.toString()
    } else {
        null
    }
}

@Composable
fun MarkCraftApp(
    navController: NavHostController = rememberNavController(),
    pendingDeepLinkDestination: TopLevelDestination? = null,
    onDeepLinkConsumed: () -> Unit = {},
    pendingPairDeepLinkUri: String? = null,
    onPairDeepLinkConsumed: () -> Unit = {},
    desktopConnectionViewModel: DesktopConnectionViewModel = hiltViewModel(),
) {
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = navBackStackEntry?.destination
    val desktopUiState by desktopConnectionViewModel.uiState.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current

    // Layer 2 & 3: Active health probe on foreground resume + periodic foreground heartbeat; stop in background
    DisposableEffect(lifecycleOwner, desktopConnectionViewModel) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> desktopConnectionViewModel.onAppForeground()
                Lifecycle.Event.ON_STOP -> desktopConnectionViewModel.onAppBackground()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            desktopConnectionViewModel.onAppBackground()
        }
    }

    // Proactively verify desktop liveness when entering desktop-dependent tabs
    LaunchedEffect(currentDestination?.route) {
        val route = currentDestination?.route
        if (route == TopLevelDestination.WATERMARK_REMOVE.route ||
            route == TopLevelDestination.WATERMARK_ADD.route
        ) {
            desktopConnectionViewModel.onDesktopScreenEntered()
        }
    }

    LaunchedEffect(pendingDeepLinkDestination) {
        val target = pendingDeepLinkDestination ?: return@LaunchedEffect
        navController.navigateToTopLevelDestination(target)
        onDeepLinkConsumed()
    }

    LaunchedEffect(pendingPairDeepLinkUri) {
        val pairUri = pendingPairDeepLinkUri ?: return@LaunchedEffect
        desktopConnectionViewModel.onHandlePairDeepLink(pairUri)
        onPairDeepLinkConsumed()
    }

    Scaffold(
        topBar = {
            DesktopConnectionStatusBar(
                status = desktopUiState.connectionStatus,
                onClick = desktopConnectionViewModel::onOpenDialog,
                onReconnectClick = desktopConnectionViewModel::onTestConnection,
                modifier = Modifier.statusBarsPadding(),
            )
        },
        bottomBar = {
            NavigationBar {
                TopLevelDestination.entries.forEach { destination ->
                    val selected = currentDestination
                        ?.hierarchy
                        ?.any { it.route == destination.route } == true

                    NavigationBarItem(
                        selected = selected,
                        onClick = { navController.navigateToTopLevelDestination(destination) },
                        icon = {
                            Icon(
                                imageVector = destination.icon,
                                contentDescription = destination.label,
                            )
                        },
                        label = { Text(text = destination.label) },
                    )
                }
            }
        },
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = TopLevelDestination.WATERMARK_REMOVE.route,
            modifier = Modifier.padding(innerPadding),
        ) {
            composable(route = TopLevelDestination.WATERMARK_REMOVE.route) {
                WatermarkRemoveRoute(
                    onNavigateToProgress = {
                        navController.navigateToTopLevelDestination(TopLevelDestination.BATCH_PROGRESS)
                    },
                )
            }
            composable(route = TopLevelDestination.WATERMARK_ADD.route) {
                WatermarkAddRoute(
                    onNavigateToProgress = {
                        navController.navigateToTopLevelDestination(TopLevelDestination.BATCH_PROGRESS)
                    },
                )
            }
            composable(route = TopLevelDestination.BATCH_PROGRESS.route) {
                BatchProgressRoute()
            }
        }
    }

    if (desktopUiState.showDialog) {
        DesktopConnectionDialog(
            state = desktopUiState,
            onDismiss = desktopConnectionViewModel::onDismissDialog,
            onTestConnection = desktopConnectionViewModel::onTestConnection,
            onUnpair = desktopConnectionViewModel::onUnpair,
            onManualIpChanged = desktopConnectionViewModel::onManualIpChanged,
            onManualPortChanged = desktopConnectionViewModel::onManualPortChanged,
            onManualPairingCodeChanged = desktopConnectionViewModel::onManualPairingCodeChanged,
            onPairManually = desktopConnectionViewModel::onPairManually,
            onQrPayloadChanged = desktopConnectionViewModel::onQrPayloadInputChanged,
            onPairFromQr = desktopConnectionViewModel::onPairFromQrOrJson,
            hasBluetoothPermission = desktopConnectionViewModel::hasBluetoothPermission,
            onLoadBondedDevices = desktopConnectionViewModel::onLoadBondedBluetoothDevices,
            onSelectBluetoothDevice = desktopConnectionViewModel::onPairViaBluetoothDevice,
        )
    }
}
