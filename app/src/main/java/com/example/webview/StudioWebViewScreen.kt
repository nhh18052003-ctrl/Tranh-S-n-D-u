package com.example.webview

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Brush
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.credentials.CredentialManager
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.auth.findActivity
import com.example.auth.signOutGoogleAccount
import com.example.drive.DriveAuthOutcome
import com.example.drive.GoogleDriveSyncManager
import com.example.ui.theme.GlassDarkCanvas
import com.example.ui.theme.GlassDarkInk
import com.example.ui.theme.GlassGraphite
import com.example.ui.theme.GlassLightCanvas
import com.example.ui.theme.GlassLightInk
import com.example.ui.theme.GlassSlateAccent
import com.example.viewmodel.StudioCloudUiState
import com.example.viewmodel.StudioViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import org.json.JSONObject

private sealed class PendingDriveAction {
    data object Connect : PendingDriveAction()
    data class Push(val ordersJson: String) : PendingDriveAction()
    data object Pull : PendingDriveAction()
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun StudioWebViewScreen(
    viewModel: StudioViewModel?,
    isGuestMode: Boolean,
    isDarkTheme: Boolean,
    onDarkThemeChanged: (Boolean) -> Unit,
    onRequestSignIn: () -> Unit
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val scope = rememberCoroutineScope()
    val credentialManager = remember(context) { CredentialManager.create(context) }
    val driveManager = remember(context) { GoogleDriveSyncManager(context.applicationContext) }

    val fallbackCloudFlow = remember { MutableStateFlow<StudioCloudUiState>(StudioCloudUiState.Loading) }
    val fallbackToastFlow = remember { MutableStateFlow<String?>(null) }
    val cloudState by (viewModel?.cloudState ?: fallbackCloudFlow).collectAsStateWithLifecycle()
    val toastEvent by (viewModel?.toastEvent ?: fallbackToastFlow).collectAsStateWithLifecycle()

    var isPageReady by remember { mutableStateOf(false) }
    var loadErrorMessage by remember { mutableStateOf<String?>(null) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var pendingFileCallback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }
    var pendingDriveAction by remember { mutableStateOf<PendingDriveAction?>(null) }

    // Full 4-side safe area insets (status bar, nav bar, and landscape display cutout)
    val safeInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
    val safeTopDp = with(density) { safeInsets.getTop(this).toDp().value }
    val safeBottomDp = with(density) { safeInsets.getBottom(this).toDp().value }
    val safeLeftDp = with(density) { safeInsets.getLeft(this, layoutDirection).toDp().value }
    val safeRightDp = with(density) { safeInsets.getRight(this, layoutDirection).toDp().value }
    val imeInsets = WindowInsets.ime

    fun notifyDriveStatus(connected: Boolean, message: String = "") {
        val quotedMsg = JSONObject.quote(message)
        webViewRef?.evaluateJavascript(
            "window.__onDriveStatusChanged && window.__onDriveStatusChanged($connected, $quotedMsg);",
            null
        )
    }

    fun executeDriveActionWithToken(action: PendingDriveAction, accessToken: String) {
        scope.launch {
            when (action) {
                PendingDriveAction.Connect -> {
                    notifyDriveStatus(true, "Đã kết nối Google Drive")
                }
                is PendingDriveAction.Push -> {
                    val result = driveManager.pushOrders(accessToken, action.ordersJson)
                    val dataArg = if (result.dataJson != null) JSONObject.quote(result.dataJson) else "null"
                    val msgArg = JSONObject.quote(result.message)
                    webViewRef?.evaluateJavascript(
                        "window.__onDrivePushResult && window.__onDrivePushResult(${result.ok}, $dataArg, $msgArg);",
                        null
                    )
                    if (result.ok) notifyDriveStatus(true, "")
                }
                PendingDriveAction.Pull -> {
                    val result = driveManager.pullOrders(accessToken)
                    val dataArg = if (result.dataJson != null) JSONObject.quote(result.dataJson) else "null"
                    val msgArg = JSONObject.quote(result.message)
                    webViewRef?.evaluateJavascript(
                        "window.__onDrivePullResult && window.__onDrivePullResult(${result.ok}, $dataArg, $msgArg);",
                        null
                    )
                    if (result.ok) notifyDriveStatus(true, "")
                }
            }
        }
    }

    fun notifyDriveActionFailure(action: PendingDriveAction, message: String) {
        val msgArg = JSONObject.quote(message)
        when (action) {
            PendingDriveAction.Connect -> notifyDriveStatus(driveManager.isConnected(), message)
            is PendingDriveAction.Push -> webViewRef?.evaluateJavascript(
                "window.__onDrivePushResult && window.__onDrivePushResult(false, null, $msgArg);",
                null
            )
            PendingDriveAction.Pull -> webViewRef?.evaluateJavascript(
                "window.__onDrivePullResult && window.__onDrivePullResult(false, null, $msgArg);",
                null
            )
        }
    }

    // 1-tap Google Drive OAuth consent resolution launcher
    val driveConsentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { activityResult ->
        val action = pendingDriveAction
        pendingDriveAction = null
        if (action == null) return@rememberLauncherForActivityResult
        val activity = context.findActivity()
        if (activityResult.resultCode != Activity.RESULT_OK || activity == null) {
            notifyDriveActionFailure(action, "Đã hủy kết nối Google Drive.")
            return@rememberLauncherForActivityResult
        }
        when (val outcome = driveManager.extractTokenFromConsentResult(activity, activityResult.data)) {
            is DriveAuthOutcome.Authorized -> executeDriveActionWithToken(action, outcome.accessToken)
            is DriveAuthOutcome.Failed -> notifyDriveActionFailure(action, outcome.message)
            is DriveAuthOutcome.NeedsConsent -> notifyDriveActionFailure(action, "Chưa hoàn tất cấp quyền Google Drive.")
        }
    }

    fun startDriveAction(action: PendingDriveAction) {
        if (isGuestMode || viewModel?.isAdmin() != true) {
            notifyDriveActionFailure(action, "Chỉ quản trị viên mới được đồng bộ Google Drive.")
            return
        }
        val activity = context.findActivity()
        if (activity == null) {
            notifyDriveActionFailure(action, "Không thể mở kết nối Google Drive lúc này.")
            return
        }
        scope.launch {
            when (val outcome = driveManager.authorize(activity)) {
                is DriveAuthOutcome.Authorized -> executeDriveActionWithToken(action, outcome.accessToken)
                is DriveAuthOutcome.NeedsConsent -> {
                    pendingDriveAction = action
                    try {
                        driveConsentLauncher.launch(IntentSenderRequest.Builder(outcome.intentSender).build())
                    } catch (e: Exception) {
                        pendingDriveAction = null
                        notifyDriveActionFailure(action, e.localizedMessage ?: "Không thể mở hộp thoại cấp quyền Drive.")
                    }
                }
                is DriveAuthOutcome.Failed -> notifyDriveActionFailure(action, outcome.message)
            }
        }
    }

    // Zero-permission Android Photo Picker (single image)
    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        val callback = pendingFileCallback
        pendingFileCallback = null
        callback?.onReceiveValue(if (uri != null) arrayOf(uri) else null)
    }

    // Zero-permission Android Photo Picker (multiple images for batch order creation)
    val multiPhotoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = 30)
    ) { uris ->
        val callback = pendingFileCallback
        pendingFileCallback = null
        callback?.onReceiveValue(if (uris.isNotEmpty()) uris.toTypedArray() else null)
    }

    // Document picker (SAF) for restoring .json backups without storage permissions
    val documentPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        val callback = pendingFileCallback
        pendingFileCallback = null
        callback?.onReceiveValue(if (uri != null) arrayOf(uri) else null)
    }

    val latestSafeTop by rememberUpdatedState(safeTopDp)
    val latestSafeBottom by rememberUpdatedState(safeBottomDp)
    val latestSafeLeft by rememberUpdatedState(safeLeftDp)
    val latestSafeRight by rememberUpdatedState(safeRightDp)

    fun pushSafeInsets(view: WebView?) {
        view?.evaluateJavascript(
            "window.__setSafeAreaInsets && window.__setSafeAreaInsets($latestSafeTop, $latestSafeBottom, $latestSafeLeft, $latestSafeRight);",
            null
        )
    }

    LaunchedEffect(safeTopDp, safeBottomDp, safeLeftDp, safeRightDp, isPageReady) {
        if (isPageReady) pushSafeInsets(webViewRef)
    }

    LaunchedEffect(isDarkTheme, isPageReady, webViewRef) {
        if (isPageReady) {
            webViewRef?.evaluateJavascript(
                "window.__syncThemeFromNative && window.__syncThemeFromNative($isDarkTheme);",
                null
            )
        }
    }

    LaunchedEffect(isGuestMode, isPageReady, webViewRef) {
        if (!isPageReady) return@LaunchedEffect
        val view = webViewRef ?: return@LaunchedEffect
        if (isGuestMode) {
            view.evaluateJavascript("window.__onGuestModeReady && window.__onGuestModeReady();", null)
        }
    }

    // Push real-time Firestore cloud state (current user, role, orders, artists) into WebView
    LaunchedEffect(cloudState, isGuestMode, isPageReady, webViewRef) {
        if (isGuestMode || !isPageReady) return@LaunchedEffect
        val view = webViewRef ?: return@LaunchedEffect
        when (val state = cloudState) {
            is StudioCloudUiState.Ready -> {
                val quoted = JSONObject.quote(state.toBridgeJson())
                view.evaluateJavascript(
                    "window.__onCloudStateUpdated && window.__onCloudStateUpdated(JSON.parse($quoted));",
                    null
                )
                if (state.isAdmin) {
                    notifyDriveStatus(driveManager.isConnected(), "")
                }
            }
            is StudioCloudUiState.Error -> {
                val quotedMsg = JSONObject.quote(state.message)
                view.evaluateJavascript(
                    "window.__onCloudError && window.__onCloudError($quotedMsg);",
                    null
                )
            }
            StudioCloudUiState.Loading -> Unit
        }
    }

    LaunchedEffect(toastEvent, isPageReady, webViewRef) {
        val msg = toastEvent ?: return@LaunchedEffect
        if (!isPageReady) return@LaunchedEffect
        val view = webViewRef ?: return@LaunchedEffect
        val quotedMsg = JSONObject.quote(msg)
        view.evaluateJavascript("window.showToast && window.showToast($quotedMsg, 'info');", null)
        viewModel?.consumeToastEvent()
    }

    // Observe IME visibility/height off-composition so zero Compose recompositions occur during keyboard slide
    LaunchedEffect(isPageReady, webViewRef) {
        if (!isPageReady) return@LaunchedEffect
        val view = webViewRef ?: return@LaunchedEffect
        var lastNotifiedVisible = false
        snapshotFlow { with(density) { imeInsets.getBottom(this).toDp().value } }
            .distinctUntilChanged()
            .collectLatest { bottomDp ->
                val visible = bottomDp > 48f
                if (visible != lastNotifiedVisible) {
                    lastNotifiedVisible = visible
                    view.evaluateJavascript(
                        "window.__setKeyboardState && window.__setKeyboardState($visible, ${if (visible) bottomDp else 0f});",
                        null
                    )
                }
                if (visible) {
                    delay(140)
                    view.evaluateJavascript(
                        "window.__setKeyboardState && window.__setKeyboardState(true, $bottomDp);",
                        null
                    )
                }
            }
    }

    // Intercept system back button so modals/menus/tabs close smoothly
    BackHandler(enabled = true) {
        val webView = webViewRef
        if (webView == null) {
            (context as? Activity)?.finish()
            return@BackHandler
        }
        webView.evaluateJavascript("window.__handleAndroidBack ? window.__handleAndroidBack() : 'exit'") { rawResult ->
            val result = rawResult?.trim('"')
            if (result == "exit") {
                (context as? Activity)?.finish()
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            pendingFileCallback?.onReceiveValue(null)
            pendingFileCallback = null
            pendingDriveAction = null
            webViewRef?.apply {
                removeJavascriptInterface("AndroidBridge")
                stopLoading()
                destroy()
            }
            webViewRef = null
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(if (isDarkTheme) GlassDarkCanvas else GlassLightCanvas)
    ) {
        AndroidView(
            modifier = Modifier
                .fillMaxSize()
                .testTag("studio_webview"),
            factory = { ctx ->
                WebView(ctx).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    setBackgroundColor(AndroidColor.TRANSPARENT)
                    overScrollMode = View.OVER_SCROLL_NEVER
                    isVerticalScrollBarEnabled = false
                    isHorizontalScrollBarEnabled = false
                    isHapticFeedbackEnabled = true

                    settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        allowFileAccess = false
                        allowContentAccess = true
                        loadWithOverviewMode = true
                        useWideViewPort = true
                        builtInZoomControls = false
                        displayZoomControls = false
                        setSupportZoom(false)
                        mediaPlaybackRequiresUserGesture = false
                        mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                        cacheMode = WebSettings.LOAD_DEFAULT
                    }

                    val bridge = AndroidWebBridge(
                        context = ctx,
                        hostViewProvider = { this },
                        onDarkThemeChanged = onDarkThemeChanged,
                        onCloudUpsertOrder = { orderJson -> viewModel?.upsertOrder(orderJson) },
                        onCloudUpsertOrdersBatch = { ordersJson -> viewModel?.upsertOrdersBatch(ordersJson) },
                        onCloudDeleteOrders = { idsJson -> viewModel?.deleteOrders(idsJson) },
                        onCloudSetAdminRole = { targetUid, email, displayName, makeAdmin ->
                            viewModel?.setDelegatedAdmin(targetUid, email, displayName, makeAdmin)
                        },
                        onCloudDeleteArtist = { targetUid, email, displayName, deleteOrders ->
                            viewModel?.deleteArtistAccount(targetUid, email, displayName, deleteOrders)
                        },
                        onCloudDeleteOwnAccount = { deleteOrders ->
                            if (!isGuestMode) {
                                viewModel?.deleteOwnAccount(deleteOrders) {
                                    driveManager.markConnected(false)
                                    signOutGoogleAccount(
                                        credentialManager = credentialManager,
                                        scope = scope,
                                        onBeforeSignOut = { viewModel.stopListeners() }
                                    )
                                }
                            }
                        },
                        onCloudRefresh = { viewModel?.initializeSession() },
                        onSignOutRequested = {
                            webViewRef?.evaluateJavascript("window.__onCloudSignedOut && window.__onCloudSignedOut();", null)
                            if (isGuestMode) {
                                onRequestSignIn()
                            } else {
                                signOutGoogleAccount(
                                    credentialManager = credentialManager,
                                    scope = scope,
                                    onBeforeSignOut = { viewModel?.stopListeners() }
                                )
                            }
                        },
                        onRequestSignIn = onRequestSignIn,
                        onDriveConnect = { startDriveAction(PendingDriveAction.Connect) },
                        onDriveDisconnect = {
                            driveManager.markConnected(false)
                            notifyDriveStatus(false, "Đã ngắt kết nối Google Drive")
                        },
                        onDrivePushOrders = { ordersJson ->
                            startDriveAction(PendingDriveAction.Push(ordersJson))
                        },
                        onDrivePullOrders = { startDriveAction(PendingDriveAction.Pull) },
                        isDriveConnectedProvider = { driveManager.isConnected() }
                    )
                    addJavascriptInterface(bridge, "AndroidBridge")

                    webViewClient = LocalAssetWebViewClient(
                        context = ctx,
                        onPageReady = {
                            loadErrorMessage = null
                            isPageReady = true
                            pushSafeInsets(this)
                        },
                        onMainFrameError = { msg ->
                            loadErrorMessage = msg
                            isPageReady = true
                        }
                    )

                    webChromeClient = object : WebChromeClient() {
                        override fun onShowFileChooser(
                            webView: WebView?,
                            filePathCallback: ValueCallback<Array<Uri>>?,
                            fileChooserParams: FileChooserParams?
                        ): Boolean {
                            pendingFileCallback?.onReceiveValue(null)
                            pendingFileCallback = filePathCallback

                            val acceptTypes = fileChooserParams?.acceptTypes.orEmpty()
                            val isImageRequest = acceptTypes.any { it.startsWith("image/") }
                            val isMultiple = fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE

                            return try {
                                when {
                                    isImageRequest && isMultiple -> {
                                        multiPhotoPickerLauncher.launch(
                                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                        )
                                    }
                                    isImageRequest -> {
                                        photoPickerLauncher.launch(
                                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                        )
                                    }
                                    else -> {
                                        documentPickerLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                                    }
                                }
                                true
                            } catch (_: Exception) {
                                pendingFileCallback?.onReceiveValue(null)
                                pendingFileCallback = null
                                false
                            }
                        }
                    }

                    webViewRef = this
                    loadUrl(LocalAssetWebViewClient.ENTRY_URL)
                }
            }
        )

        // Calm Liquid Glass splash overlay that smoothly dissolves once first paint completes
        AnimatedVisibility(
            visible = !isPageReady,
            exit = fadeOut(animationSpec = tween(durationMillis = 260))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(if (isDarkTheme) GlassDarkCanvas else GlassLightCanvas),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    val iconShape = RoundedCornerShape(24.dp)
                    Box(
                        modifier = Modifier
                            .size(68.dp)
                            .clip(iconShape)
                            .background(
                                Brush.linearGradient(
                                    if (isDarkTheme) {
                                        listOf(Color(0xFF14161A), Color(0xFF08090C))
                                    } else {
                                        listOf(Color(0xFFFFFFFF), Color(0xFFE7ECF2))
                                    }
                                )
                            )
                            .border(
                                width = 1.dp,
                                color = if (isDarkTheme) Color.White.copy(alpha = 0.14f) else Color.White.copy(alpha = 0.9f),
                                shape = iconShape
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Brush,
                            contentDescription = stringResource(R.string.app_name),
                            tint = if (isDarkTheme) GlassDarkInk else GlassGraphite,
                            modifier = Modifier.size(30.dp)
                        )
                    }
                    Spacer(modifier = Modifier.height(14.dp))
                    Text(
                        text = stringResource(R.string.app_name),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = if (isDarkTheme) GlassDarkInk else GlassLightInk
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                        color = if (isDarkTheme) Color.White.copy(alpha = 0.7f) else GlassSlateAccent
                    )
                }
            }
        }

        // Graceful error fallback if WebView fails to load
        if (loadErrorMessage != null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background)
                    .padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                Surface(
                    shape = RoundedCornerShape(26.dp),
                    tonalElevation = 4.dp,
                    shadowElevation = 6.dp
                ) {
                    Column(
                        modifier = Modifier.padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = stringResource(R.string.webview_error_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = loadErrorMessage.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Button(
                            onClick = {
                                loadErrorMessage = null
                                isPageReady = false
                                webViewRef?.loadUrl(LocalAssetWebViewClient.ENTRY_URL)
                            },
                            modifier = Modifier.testTag("reload_webview_button")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = stringResource(R.string.webview_reload)
                            )
                            Spacer(modifier = Modifier.size(8.dp))
                            Text(text = stringResource(R.string.webview_reload))
                        }
                    }
                }
            }
        }
    }
}
