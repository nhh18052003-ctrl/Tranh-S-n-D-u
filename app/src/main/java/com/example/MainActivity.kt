package com.example

import android.graphics.Color as AndroidColor
import android.os.Bundle
import java.io.File
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.example.auth.authStateFlow
import com.example.data.StudioRepository
import com.example.ui.AuthScreen
import com.example.ui.theme.MyApplicationTheme
import com.example.viewmodel.StudioViewModel
import com.example.webview.StudioWebViewScreen
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestore

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        cleanupWebViewVariationSeeds()
        val uiPrefs = getSharedPreferences("studio_ui_prefs", MODE_PRIVATE)
        val initialDark = uiPrefs.getBoolean("is_dark_theme", false)
        val initialBarStyle = if (initialDark) {
            SystemBarStyle.dark(AndroidColor.TRANSPARENT)
        } else {
            SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
        }
        enableEdgeToEdge(
            statusBarStyle = initialBarStyle,
            navigationBarStyle = initialBarStyle
        )
        setContent {
            var isDarkTheme by rememberSaveable { mutableStateOf(initialDark) }

            LaunchedEffect(isDarkTheme) {
                uiPrefs.edit().putBoolean("is_dark_theme", isDarkTheme).apply()
                val barStyle = if (isDarkTheme) {
                    SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                } else {
                    SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                }
                enableEdgeToEdge(
                    statusBarStyle = barStyle,
                    navigationBarStyle = barStyle
                )
            }

            MyApplicationTheme(darkTheme = isDarkTheme) {
                StudioAppRoot(
                    isDarkTheme = isDarkTheme,
                    onDarkThemeChanged = { dark -> isDarkTheme = dark }
                )
            }
        }
    }

    /**
     * Removes stale/unsigned Chromium variations seed cache files before WebView boots
     * without touching any user data (LocalStorage, IndexedDB, Cookies, or caches).
     */
    private fun cleanupWebViewVariationSeeds() {
        runCatching {
            val baseDir = filesDir.parentFile ?: return
            val webViewDir = File(baseDir, "app_webview")
            if (!webViewDir.isDirectory) return
            listOf("variations_seed", "variations_seed_new").forEach { name ->
                val seedFile = File(webViewDir, name)
                if (seedFile.isFile) {
                    seedFile.delete()
                }
            }
        }
    }
}

@Composable
private fun StudioAppRoot(
    isDarkTheme: Boolean,
    onDarkThemeChanged: (Boolean) -> Unit
) {
    val auth = Firebase.auth
    val currentUser by auth.authStateFlow().collectAsStateWithLifecycle(initialValue = auth.currentUser)
    var isGuestMode by rememberSaveable { mutableStateOf(false) }
    val user = currentUser

    if (user != null) {
        // Key composition and ViewModel by uid so switching accounts disposes old listeners cleanly
        key(user.uid) {
            AuthenticatedStudioHost(
                user = user,
                isDarkTheme = isDarkTheme,
                onDarkThemeChanged = onDarkThemeChanged
            )
        }
    } else if (isGuestMode) {
        key("guest_preview_session") {
            StudioWebViewScreen(
                viewModel = null,
                isGuestMode = true,
                isDarkTheme = isDarkTheme,
                onDarkThemeChanged = onDarkThemeChanged,
                onRequestSignIn = { isGuestMode = false }
            )
        }
    } else {
        AuthScreen(
            isDarkTheme = isDarkTheme,
            onToggleTheme = { onDarkThemeChanged(!isDarkTheme) },
            onAuthSuccess = { isGuestMode = false },
            onContinueAsGuest = { isGuestMode = true }
        )
    }
}

@Composable
private fun AuthenticatedStudioHost(
    user: FirebaseUser,
    isDarkTheme: Boolean,
    onDarkThemeChanged: (Boolean) -> Unit
) {
    val studioViewModel: StudioViewModel = viewModel(
        key = user.uid,
        factory = viewModelFactory {
            initializer {
                val app = checkNotNull(this[APPLICATION_KEY]) {
                    "APPLICATION_KEY missing from CreationExtras"
                }
                val databaseId = app.getString(R.string.firestore_database_id)
                val db = FirebaseFirestore.getInstance(databaseId)
                StudioViewModel(
                    repository = StudioRepository(db),
                    currentUser = user
                )
            }
        }
    )

    StudioWebViewScreen(
        viewModel = studioViewModel,
        isGuestMode = false,
        isDarkTheme = isDarkTheme,
        onDarkThemeChanged = onDarkThemeChanged,
        onRequestSignIn = {}
    )
}
