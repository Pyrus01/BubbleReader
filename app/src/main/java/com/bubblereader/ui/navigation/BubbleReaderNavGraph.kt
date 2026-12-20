package com.bubblereader.ui.navigation

import android.app.Application
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.bubblereader.ui.library.LibraryScreen
import com.bubblereader.ui.library.LibraryViewModel
import com.bubblereader.ui.reader.ReaderScreen
import com.bubblereader.ui.reader.ReaderViewModel

@Composable
fun BubbleReaderNavGraph() {
    val navController = rememberNavController()
    val application = LocalContext.current.applicationContext as Application

    NavHost(
        navController = navController,
        startDestination = Routes.LIBRARY,
    ) {
        composable(Routes.LIBRARY) {
            val libraryViewModel: LibraryViewModel = viewModel()
            LibraryScreen(
                viewModel = libraryViewModel,
                onOpenComic = { comicId ->
                    if (navController.currentBackStackEntry?.lifecycle?.currentState == Lifecycle.State.RESUMED) {
                        navController.navigate(Routes.reader(comicId)) {
                            launchSingleTop = true
                        }
                    }
                },
            )
        }

        composable(
            route = Routes.READER,
            arguments = listOf(navArgument("comicId") { type = NavType.LongType }),
        ) { backStackEntry ->
            val comicId = backStackEntry.arguments?.getLong("comicId") ?: return@composable
            val readerViewModel: ReaderViewModel = viewModel(
                factory = ReaderViewModel.Factory(application, comicId),
            )
            ReaderScreen(
                viewModel = readerViewModel,
                onNavigateBack = {
                    if (navController.currentBackStackEntry?.lifecycle?.currentState == Lifecycle.State.RESUMED &&
                        navController.previousBackStackEntry != null
                    ) {
                        navController.popBackStack()
                    }
                },
            )
        }
    }
}
