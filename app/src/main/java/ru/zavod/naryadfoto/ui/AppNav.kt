package ru.zavod.naryadfoto.ui

import androidx.compose.runtime.Composable
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import ru.zavod.naryadfoto.AppGraph
import ru.zavod.naryadfoto.ui.screens.AiModelScreen
import ru.zavod.naryadfoto.ui.screens.CaptureScreen
import ru.zavod.naryadfoto.ui.screens.CreateTaskScreen
import ru.zavod.naryadfoto.ui.screens.TaskListScreen
import ru.zavod.naryadfoto.ui.screens.TaskScreen
import ru.zavod.naryadfoto.ui.screens.NaryadViewScreen
import ru.zavod.naryadfoto.ui.screens.OrderStartScreen
import ru.zavod.naryadfoto.ui.screens.ViewerScreen

@Composable
fun AppNav(graph: AppGraph) {
    val nav = rememberNavController()
    NavHost(navController = nav, startDestination = "list") {
        composable("list") {
            TaskListScreen(
                graph = graph,
                onCreate = { nav.navigate("create") },
                onOpen = { id -> nav.navigate("task/$id") },
                onAi = { nav.navigate("ai") },
            )
        }
        composable("create") {
            CreateTaskScreen(
                graph = graph,
                onCreated = { id ->
                    nav.navigate("task/$id") { popUpTo("create") { inclusive = true } }
                },
                onCancel = { nav.popBackStack() },
            )
        }
        composable(
            route = "task/{id}",
            arguments = listOf(navArgument("id") { type = NavType.LongType }),
        ) { entry ->
            TaskScreen(graph = graph, nav = nav, zanieId = entry.arguments!!.getLong("id"))
        }
        composable(
            route = "orderStart/{id}",
            arguments = listOf(navArgument("id") { type = NavType.LongType }),
        ) { entry ->
            val id = entry.arguments!!.getLong("id")
            OrderStartScreen(
                graph = graph,
                naryadId = id,
                onDone = {
                    // без автоформы: заполнение наряда — по желанию, через карандаш
                    nav.navigate("order/$id") { popUpTo("orderStart/$id") { inclusive = true } }
                },
            )
        }
        composable(
            route = "order/{id}?edit={edit}",
            arguments = listOf(
                navArgument("id") { type = NavType.LongType },
                navArgument("edit") {
                    type = NavType.BoolType
                    defaultValue = false
                },
            ),
        ) { entry ->
            NaryadViewScreen(
                graph = graph,
                nav = nav,
                naryadId = entry.arguments!!.getLong("id"),
                autoEdit = entry.arguments!!.getBoolean("edit"),
            )
        }
        composable(
            route = "capture/{id}/{mode}",
            arguments = listOf(
                navArgument("id") { type = NavType.LongType },
                navArgument("mode") { type = NavType.StringType },
            ),
        ) { entry ->
            CaptureScreen(
                graph = graph,
                nav = nav,
                naryadId = entry.arguments!!.getLong("id"),
                sheetMode = entry.arguments!!.getString("mode") == "sheet",
            )
        }
        composable("ai") {
            AiModelScreen(graph = graph, onBack = { nav.popBackStack() })
        }
        composable(
            route = "viewer/{photoId}",
            arguments = listOf(navArgument("photoId") { type = NavType.LongType }),
        ) { entry ->
            ViewerScreen(graph = graph, nav = nav, photoId = entry.arguments!!.getLong("photoId"))
        }
    }
}
