package art.anjing.tigertv.ui

import art.anjing.tigertv.TigerTVApplication
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.Lifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.dialog
import androidx.compose.ui.window.DialogProperties
import androidx.navigation.compose.rememberNavController
import art.anjing.tigertv.ui.detail.DetailScreen
import art.anjing.tigertv.ui.home.HomeScreen
import art.anjing.tigertv.ui.home.SearchScreen
import art.anjing.tigertv.ui.settings.SettingsScreen
import art.anjing.tigertv.ui.player.PlayerScreen
import art.anjing.tigertv.ui.results.ResultsScreen
import art.anjing.tigertv.ui.viewmodel.TigerTVViewModel
import art.anjing.tigertv.ui.viewmodel.TigerTVViewModelFactory
import kotlinx.coroutines.flow.first

sealed class Screen(val route: String) {
    data object Home : Screen("home")
    data object Search : Screen("search")
    data object Settings : Screen("settings")
    data object DanmakuSettings : Screen("settings/danmaku")
    data object Results : Screen("results")
    data object Episodes : Screen("episodes")
    data object Player : Screen("player")
    data object RecentPlayer : Screen("recent-player")
}

@Composable
fun TigerTVApp(
    navController: NavHostController = rememberNavController()
) {
    val application = LocalContext.current.applicationContext as TigerTVApplication
    val viewModel: TigerTVViewModel = viewModel(
        factory = remember(application) { TigerTVViewModelFactory(application) }
    )

    TigerTVNavHost(viewModel, navController)
}

@Composable
internal fun TigerTVNavHost(viewModel: TigerTVViewModel, navController: NavHostController) {
    NavHost(
        navController = navController,
        startDestination = Screen.Home.route,
        enterTransition = { EnterTransition.None },
        exitTransition = { ExitTransition.None },
    ) {
        composable(Screen.Home.route) {
            HomeScreen(viewModel,
                onSearch = { navController.navigateSingle(Screen.Search.route) },
                onSettings = { navController.navigateSingle(Screen.Settings.route) },
                onResults = { navController.navigateSingle(Screen.Results.route) },
                onRecent = {
                    viewModel.openRecentPlayback(it)
                    navController.navigateSingle(Screen.Episodes.route)
                })
        }
        composable(Screen.Search.route) {
            SearchScreen(viewModel, onResults = { navController.navigateSingle(Screen.Results.route) })
        }
        // This destination covers the viewport and keeps any current player session alive underneath.
        dialog(Screen.Settings.route, dialogProperties = DialogProperties(usePlatformDefaultWidth = false)) {
            SettingsScreen()
        }
        dialog(Screen.DanmakuSettings.route, dialogProperties = DialogProperties(usePlatformDefaultWidth = false)) {
            SettingsScreen(focusDanmaku = true)
        }
        composable(Screen.Results.route) { entry ->
            if (viewModel.submittedKeyword.isEmpty()) {
                RecoverHome(navController, entry)
                return@composable
            }
            ResultsScreen(
                viewModel = viewModel,
                onSearch = {
                    viewModel.clearResults()
                    navController.popBackStack()
                    if (navController.currentDestination?.route != Screen.Search.route) {
                        navController.navigateSingle(Screen.Search.route)
                    }
                },
                onBack = {
                    navController.popBackStack()
                    viewModel.clearResults()
                },
                onSelectResult = { result ->
                    viewModel.openWork(result)
                    navController.navigateSingle(Screen.Episodes.route)
                }
            )
        }
        composable(Screen.Episodes.route) { entry ->
            if (viewModel.selectedResult == null) {
                RecoverHome(navController, entry)
                return@composable
            }
            val exactEpisode = viewModel.exactRecentEpisode
            LaunchedEffect(exactEpisode) {
                if (exactEpisode != null) viewModel.takeExactRecentEpisode()?.let { index ->
                    viewModel.selectEpisode(index)
                    navController.navigate(Screen.RecentPlayer.route) {
                        popUpTo(Screen.Episodes.route) { inclusive = true }
                    }
                }
            }
            if (exactEpisode != null) return@composable
            DetailScreen(
                viewModel = viewModel,
                onBack = {
                    viewModel.leaveDetail()
                    navController.popBackStack()
                },
                onPlay = { index ->
                    viewModel.selectEpisode(index)
                    navController.navigateSingle(Screen.Player.route)
                }
            )
        }
        for (screen in listOf(Screen.Player, Screen.RecentPlayer)) {
            composable(screen.route) { entry ->
                if (viewModel.playbackSession == null) {
                    RecoverHome(navController, entry)
                    return@composable
                }
                val fromRecent = screen == Screen.RecentPlayer
                PlayerScreen(
                    viewModel = viewModel,
                    onSettings = { navController.navigateSingle(Screen.DanmakuSettings.route) },
                    onExitCleanup = {
                        if (fromRecent) viewModel.leaveDetail()
                        else viewModel.returnFromPlayback(viewModel.selectedEpisodeIndex.takeIf { it >= 0 })
                    },
                    onChooseSource = if (fromRecent) {
                        {
                            navController.navigate(Screen.Episodes.route) {
                                popUpTo(Screen.RecentPlayer.route) { inclusive = true }
                            }
                        }
                    } else null,
                    onBack = { navController.popBackStack() }
                )
            }
        }
    }
}

private fun NavHostController.navigateSingle(route: String) = navigate(route) { launchSingleTop = true }

@Composable
private fun RecoverHome(navController: NavHostController, entry: NavBackStackEntry) {
    LaunchedEffect(entry) {
        entry.lifecycle.currentStateFlow.first { it == Lifecycle.State.RESUMED }
        if (navController.currentBackStackEntry == entry) navController.popBackStack(Screen.Home.route, inclusive = false)
    }
}
