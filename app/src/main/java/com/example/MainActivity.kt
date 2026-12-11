package com.example

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.MonitorHeart
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.Dashboard
import androidx.compose.material.icons.outlined.MonitorHeart
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.VpnKey
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.example.data.ThemeMode
import com.example.ui.NexlinkViewModel
import com.example.ui.screens.ActiveConnectionScreen
import com.example.ui.screens.DashboardScreen
import com.example.ui.screens.DiagnosticsScreen
import com.example.ui.screens.FindScreen
import com.example.ui.screens.HistoryScreen
import com.example.ui.screens.OnboardingScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.screens.ShareScreen
import com.example.ui.theme.NexlinkTheme
import kotlinx.serialization.Serializable

@Serializable data object OnboardingRoute

@Serializable data object DashboardRoute

@Serializable data object ShareRoute

@Serializable data object FindRoute

@Serializable data object ActiveConnectionRoute

@Serializable data object HistoryRoute

@Serializable data object DiagnosticsRoute

@Serializable data object SettingsRoute

private data class TopDestination(
  val route: Any,
  val labelRes: Int,
  val selectedIcon: ImageVector,
  val unselectedIcon: ImageVector,
  val testTag: String,
)

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    setContent {
      val viewModel: NexlinkViewModel = viewModel()
      val state by viewModel.uiState.collectAsStateWithLifecycle()
      val darkTheme =
        when (state.settings.themeMode) {
          ThemeMode.SYSTEM -> isSystemInDarkTheme()
          ThemeMode.LIGHT -> false
          ThemeMode.DARK -> true
        }
      NexlinkTheme(darkTheme = darkTheme) {
        NexlinkApp(viewModel = viewModel)
      }
    }
  }
}

@Composable
fun NexlinkApp(viewModel: NexlinkViewModel = viewModel()) {
  val state by viewModel.uiState.collectAsStateWithLifecycle()
  val navController = rememberNavController()
  val context = LocalContext.current

  val vpnConsentLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
      viewModel.onVpnConsentResult(result.resultCode == Activity.RESULT_OK)
    }

  val notificationPermissionLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { _ ->
      viewModel.startSharingSession()
    }

  LaunchedEffect(state.pendingVpnGrant) {
    if (state.pendingVpnGrant != null) {
      val intent = viewModel.prepareVpnIntent()
      if (intent != null) {
        vpnConsentLauncher.launch(intent)
      } else {
        viewModel.onVpnConsentResult(true)
      }
    }
  }

  val startSharingWithPermissions = {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
      ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
      PackageManager.PERMISSION_GRANTED
    ) {
      notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    } else {
      viewModel.startSharingSession()
    }
  }

  val destinations =
    listOf(
      TopDestination(
        route = DashboardRoute,
        labelRes = R.string.nav_dashboard,
        selectedIcon = Icons.Filled.Dashboard,
        unselectedIcon = Icons.Outlined.Dashboard,
        testTag = "nav_dashboard",
      ),
      TopDestination(
        route = ShareRoute,
        labelRes = R.string.nav_share,
        selectedIcon = Icons.Filled.CloudUpload,
        unselectedIcon = Icons.Outlined.CloudUpload,
        testTag = "nav_share",
      ),
      TopDestination(
        route = FindRoute,
        labelRes = R.string.nav_connect,
        selectedIcon = Icons.Filled.VpnKey,
        unselectedIcon = Icons.Outlined.VpnKey,
        testTag = "nav_find",
      ),
      TopDestination(
        route = DiagnosticsRoute,
        labelRes = R.string.nav_diagnostics,
        selectedIcon = Icons.Filled.MonitorHeart,
        unselectedIcon = Icons.Outlined.MonitorHeart,
        testTag = "nav_diagnostics",
      ),
      TopDestination(
        route = SettingsRoute,
        labelRes = R.string.nav_settings,
        selectedIcon = Icons.Filled.Settings,
        unselectedIcon = Icons.Outlined.Settings,
        testTag = "nav_settings",
      ),
    )

  val backStackEntry by navController.currentBackStackEntryAsState()
  val currentDest = backStackEntry?.destination
  val showChrome = currentDest?.hasRoute(OnboardingRoute::class) != true

  LaunchedEffect(state.settings.hasCompletedOnboarding) {
    val onOnboarding = currentDest?.hasRoute(OnboardingRoute::class) == true
    if (state.settings.hasCompletedOnboarding && onOnboarding) {
      navController.navigate(DashboardRoute) {
        popUpTo(OnboardingRoute) { inclusive = true }
      }
    } else if (!state.settings.hasCompletedOnboarding && currentDest != null && !onOnboarding) {
      navController.navigate(OnboardingRoute) {
        launchSingleTop = true
      }
    }
  }

  val navigateTop: (Any) -> Unit = { target ->
    navController.navigate(target) {
      popUpTo(navController.graph.findStartDestination().id) { saveState = true }
      launchSingleTop = true
      restoreState = true
    }
  }

  BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
    val useRail = maxWidth >= 600.dp

    Scaffold(
      modifier = Modifier.fillMaxSize(),
      contentWindowInsets = WindowInsets(0, 0, 0, 0),
      bottomBar = {
        if (showChrome && !useRail) {
          NavigationBar(windowInsets = WindowInsets.navigationBars) {
            destinations.forEach { dest ->
              val selected = currentDest?.hasRoute(dest.route::class) == true
              NavigationBarItem(
                selected = selected,
                onClick = { navigateTop(dest.route) },
                icon = {
                  Icon(
                    imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                    contentDescription = stringResource(dest.labelRes),
                  )
                },
                label = { Text(stringResource(dest.labelRes)) },
                modifier = Modifier.testTag(dest.testTag),
              )
            }
          }
        }
      },
    ) { innerPadding ->
      Row(
        modifier =
          Modifier.fillMaxSize()
            .padding(innerPadding)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)),
      ) {
        if (showChrome && useRail) {
          NavigationRail {
            destinations.forEach { dest ->
              val selected = currentDest?.hasRoute(dest.route::class) == true
              NavigationRailItem(
                selected = selected,
                onClick = { navigateTop(dest.route) },
                icon = {
                  Icon(
                    imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                    contentDescription = stringResource(dest.labelRes),
                  )
                },
                label = { Text(stringResource(dest.labelRes)) },
                modifier = Modifier.testTag(dest.testTag),
              )
            }
          }
        }

        Box(
          modifier = Modifier.fillMaxSize().padding(top = 8.dp),
          contentAlignment = Alignment.TopCenter,
        ) {
          NavHost(
            navController = navController,
            startDestination =
              if (state.settings.hasCompletedOnboarding) DashboardRoute else OnboardingRoute,
            modifier = Modifier.widthIn(max = 720.dp).fillMaxSize(),
          ) {
            composable<OnboardingRoute> {
              OnboardingScreen(
                state = state,
                onTestBackend = { url -> viewModel.checkBackendHealth(url) },
                onCompleteOnboarding = { updatedSettings ->
                  viewModel.completeOnboarding(updatedSettings)
                  navController.navigate(DashboardRoute) {
                    popUpTo(OnboardingRoute) { inclusive = true }
                  }
                },
              )
            }
            composable<DashboardRoute> {
              DashboardScreen(
                state = state,
                onNavigateToShare = { navigateTop(ShareRoute) },
                onNavigateToFind = { navigateTop(FindRoute) },
                onNavigateToActiveConnection = { navController.navigate(ActiveConnectionRoute) },
                onNavigateToHistory = { navController.navigate(HistoryRoute) },
                onNavigateToDiagnostics = { navigateTop(DiagnosticsRoute) },
                onRefreshUplink = viewModel::refreshUplink,
                onDisconnect = { viewModel.disconnectAll(true) },
              )
            }
            composable<ShareRoute> {
              ShareScreen(
                state = state,
                onStartSharing = startSharingWithPermissions,
                onStopSharing = { viewModel.disconnectAll(true) },
                onApproveRequest = viewModel::approveIncomingRequest,
                onRejectRequest = viewModel::rejectIncomingRequest,
                onRefreshUplink = viewModel::refreshUplink,
                onOpenActiveMonitor = { navController.navigate(ActiveConnectionRoute) },
                onClearError = viewModel::clearError,
              )
            }
            composable<FindRoute> {
              FindScreen(
                state = state,
                onRequestAccess = { code -> viewModel.requestAccessToProvider(code) },
                onQrScanned = viewModel::connectFromQrScan,
                onRefreshProviders = viewModel::refreshProviders,
                onDisconnect = { viewModel.disconnectAll(true) },
                onOpenActiveMonitor = { navController.navigate(ActiveConnectionRoute) },
                onVerifyIp = viewModel::verifyPublicIp,
                onClearError = viewModel::clearError,
              )
            }
            composable<ActiveConnectionRoute> {
              ActiveConnectionScreen(
                state = state,
                onVerifyIp = viewModel::verifyPublicIp,
                onDisconnect = { viewModel.disconnectAll(true) },
                onNavigateBack = { navController.popBackStack() },
                onNavigateToShare = { navigateTop(ShareRoute) },
                onNavigateToReceive = { navigateTop(FindRoute) },
              )
            }
            composable<HistoryRoute> {
              HistoryScreen(
                state = state,
                onClearHistory = viewModel::clearHistory,
                onNavigateBack = { navController.popBackStack() },
              )
            }
            composable<DiagnosticsRoute> {
              DiagnosticsScreen(
                state = state,
                onCheckBackendHealth = { viewModel.checkBackendHealth() },
                onProbeRelay = viewModel::probeUdpRelay,
                onProbeStun = viewModel::probeStunEndpoint,
                onRunNativeSelfTest = viewModel::runNativeGatewaySelfTest,
                onVerifyIp = viewModel::verifyPublicIp,
                onClearLogs = viewModel::clearDiagnosticLogs,
              )
            }
            composable<SettingsRoute> {
              SettingsScreen(
                state = state,
                onSaveSettings = viewModel::saveSettings,
                onTestBackendHealth = { url -> viewModel.checkBackendHealth(url) },
                onReopenOnboarding = {
                  viewModel.reopenOnboarding()
                  navController.navigate(OnboardingRoute) { launchSingleTop = true }
                },
              )
            }
          }
        }
      }
    }
  }
}
