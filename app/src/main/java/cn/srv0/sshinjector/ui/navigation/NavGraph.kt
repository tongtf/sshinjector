package cn.srv0.sshinjector.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import cn.srv0.sshinjector.ui.screen.dashboard.DashboardScreen
import cn.srv0.sshinjector.ui.screen.keymanager.KeyAddScreen
import cn.srv0.sshinjector.ui.screen.keymanager.KeyManagerScreen
import cn.srv0.sshinjector.ui.screen.routing.MultiExitRulesScreen
import cn.srv0.sshinjector.ui.screen.routing.MultiExitScreen
import cn.srv0.sshinjector.ui.screen.server.ServerEditScreen
import cn.srv0.sshinjector.ui.screen.server.ServerListScreen
import cn.srv0.sshinjector.ui.screen.server.ServerWizardScreen
import cn.srv0.sshinjector.ui.screen.settings.AdBlockSettingsScreen
import cn.srv0.sshinjector.ui.screen.settings.DomainListSettingsScreen
import cn.srv0.sshinjector.ui.screen.settings.DomainStatsScreen
import cn.srv0.sshinjector.ui.screen.settings.HelpDestination
import cn.srv0.sshinjector.ui.screen.settings.HelpScreen
import cn.srv0.sshinjector.ui.screen.settings.LogScreen
import cn.srv0.sshinjector.ui.screen.settings.ResourceProfileScreen
import cn.srv0.sshinjector.ui.screen.settings.SettingsScreen
import cn.srv0.sshinjector.ui.screen.settings.SuggestionReviewScreen
import cn.srv0.sshinjector.ui.screen.whitelist.WhitelistScreen

@Composable
fun AppNavGraph(
    navController: NavHostController,
    modifier: Modifier = Modifier,
) {
    NavHost(
        navController = navController,
        startDestination = "dashboard",
        modifier = modifier,
    ) {
        composable("dashboard") {
            DashboardScreen(
                onNavigateToServerAdd = { navController.navigate("server/edit/-1") },
                onNavigateToWizard = { navController.navigate("server/wizard") },
                onNavigateToServerEdit = { id -> navController.navigate("server/edit/$id") },
                onNavigateToKeys = { navController.navigate("keys") },
                onNavigateToKeyAdd = { navController.navigate("key/add") },
                onNavigateToSettings = { navController.navigate("settings") },
            )
        }
        composable("servers") {
            ServerListScreen(
                onAddServer = { navController.navigate("server/edit/-1") },
                onAddWizard = { navController.navigate("server/wizard") },
                onEditServer = { id -> navController.navigate("server/edit/$id") },
                onNavigateBack = { navController.popBackStack() },
            )
        }
        composable("server/edit/{serverId}") { backStackEntry ->
            val serverId = backStackEntry.arguments?.getString("serverId")?.toLongOrNull() ?: -1L
            ServerEditScreen(
                serverId = serverId,
                onSave = { navController.popBackStack() },
                onCancel = { navController.popBackStack() },
                onNavigateToWizard = { navController.navigate("server/wizard") },
            )
        }
        composable("server/wizard") {
            ServerWizardScreen(
                onFinish = { navController.popBackStack() },
                onCancel = { navController.popBackStack() },
            )
        }
        composable("whitelist") {
            WhitelistScreen(
                onNavigateBack = { navController.popBackStack() },
                onNavigateToSettings = { navController.navigate("settings") },
            )
        }
        composable("settings") {
            SettingsScreen(
                onNavigateToAdBlock = { navController.navigate("ad_block_settings") },
                onNavigateToDomainListSettings = { navController.navigate("domain_list_settings") },
                onNavigateToWhitelist = { navController.navigate("whitelist") },
                onNavigateToServerManagement = { navController.navigate("servers") },
                onNavigateToKeyManagement = { navController.navigate("keys") },
                onNavigateToLogs = { navController.navigate("logs") },
                onNavigateToDomainStats = { navController.navigate("domain_stats") },
                onNavigateToMultiExit = { navController.navigate("multi_exit") },
                onNavigateToResourceProfile = { navController.navigate("resource_profile") },
                onNavigateToHelp = { navController.navigate("help") },
            )
        }
        composable("help") {
            HelpScreen(
                onBack = { navController.popBackStack() },
                onOpen = { destination ->
                    when (destination) {
                        HelpDestination.ADD_SERVER -> navController.navigate("server/wizard")
                        HelpDestination.CONNECT ->
                            navController.navigate("dashboard") {
                                // 不能用 inclusive = true: 那会销毁既有 Dashboard 条目并重建
                                // MainViewModel, 丢掉"连接中/待授权"状态。保留它并复用同一个条目。
                                popUpTo("dashboard") { inclusive = false }
                                launchSingleTop = true
                                restoreState = true
                            }
                        HelpDestination.WHITELIST -> navController.navigate("whitelist")
                        HelpDestination.LOGS -> navController.navigate("logs")
                        HelpDestination.MULTI_EXIT -> navController.navigate("multi_exit")
                        HelpDestination.STATS -> navController.navigate("domain_stats")
                        HelpDestination.RESOURCE -> navController.navigate("resource_profile")
                    }
                },
            )
        }
        composable("resource_profile") {
            ResourceProfileScreen(onNavigateBack = { navController.popBackStack() })
        }
        composable("multi_exit") {
            MultiExitScreen(
                onBack = { navController.popBackStack() },
                onEditRules = { navController.navigate("multi_exit_rules") },
            )
        }
        composable("multi_exit_rules") {
            MultiExitRulesScreen(onBack = { navController.popBackStack() })
        }
        composable("domain_stats") {
            DomainStatsScreen(
                onBack = { navController.popBackStack() },
                onOpenSuggestions = { navController.navigate("domain_stats_suggestions") },
            )
        }
        composable("domain_stats_suggestions") {
            SuggestionReviewScreen(onBack = { navController.popBackStack() })
        }
        composable("domain_list_settings") {
            DomainListSettingsScreen(onNavigateBack = { navController.popBackStack() })
        }
        composable("ad_block_settings") {
            AdBlockSettingsScreen(onNavigateBack = { navController.popBackStack() })
        }
        composable("logs") {
            LogScreen(onNavigateBack = { navController.popBackStack() })
        }
        composable("keys") {
            KeyManagerScreen(onNavigateBack = { navController.popBackStack() })
        }
        composable("key/add") {
            KeyAddScreen(onNavigateBack = { navController.popBackStack() })
        }
    }
}
