package com.example.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.material.icons.rounded.Brush
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.credentials.CredentialManager
import com.example.R
import com.example.auth.attemptAutoSignIn
import com.example.auth.onGoogleSignInClicked
import com.example.ui.theme.GlassDarkCanvas
import com.example.ui.theme.GlassDarkInk
import com.example.ui.theme.GlassGraphite
import com.example.ui.theme.GlassLightCanvas
import com.example.ui.theme.GlassLightInk
import com.example.ui.theme.GlassSlateAccent

@Composable
fun AuthScreen(
    isDarkTheme: Boolean,
    onToggleTheme: () -> Unit,
    onAuthSuccess: () -> Unit,
    onContinueAsGuest: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val credentialManager = remember(context) { CredentialManager.create(context) }

    var isLoading by remember { mutableStateOf(false) }
    var isCheckingAutoSignIn by remember { mutableStateOf(true) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        attemptAutoSignIn(
            context = context,
            credentialManager = credentialManager,
            onAuthSuccess = {
                isCheckingAutoSignIn = false
                onAuthSuccess()
            },
            onUnauthenticated = {
                isCheckingAutoSignIn = false
            },
            scope = scope
        )
    }

    val canvasBrush = if (isDarkTheme) {
        Brush.verticalGradient(listOf(GlassDarkCanvas, GlassDarkCanvas))
    } else {
        Brush.linearGradient(listOf(Color(0xFFE8EDF3), GlassLightCanvas, Color(0xFFEAECEB)))
    }
    val cardBg = if (isDarkTheme) Color(0xFF0C0D11) else Color.White.copy(alpha = 0.88f)
    val cardBorder = if (isDarkTheme) Color.White.copy(alpha = 0.11f) else Color.White.copy(alpha = 0.94f)
    val inkColor = if (isDarkTheme) GlassDarkInk else GlassLightInk
    val secondaryInk = if (isDarkTheme) Color(0xFF9EA6B5) else Color(0xFF5B6370)

    val triggerSignIn = {
        if (!isLoading) {
            errorMessage = null
            isLoading = true
            onGoogleSignInClicked(
                context = context,
                credentialManager = credentialManager,
                onAuthSuccess = {
                    isLoading = false
                    onAuthSuccess()
                },
                onAuthError = { msg ->
                    isLoading = false
                    errorMessage = msg
                },
                scope = scope,
                onAuthCancelled = {
                    isLoading = false
                }
            )
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(canvasBrush)
            .windowInsetsPadding(WindowInsets.safeDrawing)
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val isWideLayout = maxWidth >= 640.dp
            val isCompactHeight = maxHeight < 500.dp

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = if (isCompactHeight) 16.dp else 28.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = if (isWideLayout) 680.dp else 390.dp)
                        .border(1.dp, cardBorder, RoundedCornerShape(30.dp)),
                    shape = RoundedCornerShape(30.dp),
                    color = cardBg,
                    tonalElevation = 0.dp
                ) {
                    if (isWideLayout) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 32.dp, vertical = if (isCompactHeight) 24.dp else 34.dp),
                            horizontalArrangement = Arrangement.spacedBy(28.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            AuthMinimalBrand(
                                isDarkTheme = isDarkTheme,
                                inkColor = inkColor,
                                secondaryInk = secondaryInk,
                                centered = false,
                                modifier = Modifier.weight(1f)
                            )
                            AuthMinimalActions(
                                isDarkTheme = isDarkTheme,
                                inkColor = inkColor,
                                isLoading = isLoading,
                                isCheckingAutoSignIn = isCheckingAutoSignIn,
                                errorMessage = errorMessage,
                                onSignInClick = triggerSignIn,
                                onGuestClick = onContinueAsGuest,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    } else {
                        Column(
                            modifier = Modifier.padding(horizontal = 26.dp, vertical = 34.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            AuthMinimalBrand(
                                isDarkTheme = isDarkTheme,
                                inkColor = inkColor,
                                secondaryInk = secondaryInk,
                                centered = true
                            )
                            Spacer(modifier = Modifier.height(28.dp))
                            AuthMinimalActions(
                                isDarkTheme = isDarkTheme,
                                inkColor = inkColor,
                                isLoading = isLoading,
                                isCheckingAutoSignIn = isCheckingAutoSignIn,
                                errorMessage = errorMessage,
                                onSignInClick = triggerSignIn,
                                onGuestClick = onContinueAsGuest
                            )
                        }
                    }
                }
            }
        }

        IconButton(
            onClick = onToggleTheme,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(14.dp)
                .size(48.dp)
                .clip(CircleShape)
                .background(if (isDarkTheme) Color(0xFF14161C) else Color.White.copy(alpha = 0.84f))
                .border(1.dp, cardBorder, CircleShape)
                .testTag("auth_theme_toggle_button")
        ) {
            Icon(
                imageVector = if (isDarkTheme) Icons.Rounded.LightMode else Icons.Rounded.DarkMode,
                contentDescription = stringResource(R.string.auth_theme_toggle_cd),
                tint = inkColor
            )
        }
    }
}

@Composable
private fun AuthMinimalBrand(
    isDarkTheme: Boolean,
    inkColor: Color,
    secondaryInk: Color,
    centered: Boolean,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier,
        horizontalAlignment = if (centered) Alignment.CenterHorizontally else Alignment.Start
    ) {
        Box(
            modifier = Modifier
                .size(64.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(
                    Brush.linearGradient(
                        if (isDarkTheme) {
                            listOf(Color(0xFF1B1E26), Color(0xFF0E1015))
                        } else {
                            listOf(GlassGraphite, GlassSlateAccent)
                        }
                    )
                )
                .border(
                    width = 1.dp,
                    color = Color.White.copy(alpha = if (isDarkTheme) 0.16f else 0.45f),
                    shape = RoundedCornerShape(20.dp)
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Rounded.Brush,
                contentDescription = stringResource(R.string.auth_logo_cd),
                tint = Color.White,
                modifier = Modifier.size(30.dp)
            )
        }

        Spacer(modifier = Modifier.height(18.dp))

        Text(
            text = stringResource(R.string.auth_title),
            style = MaterialTheme.typography.headlineSmall.copy(
                fontWeight = FontWeight.Bold,
                letterSpacing = (-0.4).sp
            ),
            color = inkColor,
            textAlign = if (centered) TextAlign.Center else TextAlign.Start
        )

        Spacer(modifier = Modifier.height(6.dp))

        Text(
            text = stringResource(R.string.auth_subtitle),
            style = MaterialTheme.typography.bodyMedium,
            color = secondaryInk,
            textAlign = if (centered) TextAlign.Center else TextAlign.Start
        )
    }
}

@Composable
private fun AuthMinimalActions(
    isDarkTheme: Boolean,
    inkColor: Color,
    isLoading: Boolean,
    isCheckingAutoSignIn: Boolean,
    errorMessage: String?,
    onSignInClick: () -> Unit,
    onGuestClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val busy = isLoading || isCheckingAutoSignIn

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (!errorMessage.isNullOrBlank()) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = Color(0xFF9E525E).copy(alpha = 0.14f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = errorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isDarkTheme) Color(0xFFD995A0) else Color(0xFF8C3E4A),
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                    textAlign = TextAlign.Center
                )
            }
        }

        Button(
            onClick = onSignInClick,
            enabled = !busy,
            shape = RoundedCornerShape(18.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (isDarkTheme) Color(0xFFF2F4F8) else GlassGraphite,
                contentColor = if (isDarkTheme) Color.Black else Color.White,
                disabledContainerColor = if (isDarkTheme) Color(0xFF23262E) else GlassGraphite.copy(alpha = 0.72f),
                disabledContentColor = if (isDarkTheme) Color(0xFFB5BDCB) else Color.White.copy(alpha = 0.9f)
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp)
                .testTag("google_sign_in_button")
        ) {
            if (busy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = if (isDarkTheme) Color(0xFFF2F4F8) else Color.White
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = stringResource(R.string.auth_signing_in),
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold)
                )
            } else {
                Icon(
                    imageVector = Icons.Rounded.AccountCircle,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(9.dp))
                Text(
                    text = stringResource(R.string.auth_sign_in_google),
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold)
                )
            }
        }

        OutlinedButton(
            onClick = onGuestClick,
            shape = RoundedCornerShape(18.dp),
            border = BorderStroke(
                width = 1.dp,
                color = if (isDarkTheme) Color.White.copy(alpha = 0.14f) else Color(0xFF1C2330).copy(alpha = 0.12f)
            ),
            colors = ButtonDefaults.outlinedButtonColors(
                containerColor = if (isDarkTheme) Color(0xFF13151B) else Color(0xFFF4F6FA),
                contentColor = inkColor
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .testTag("guest_sign_in_button")
        ) {
            Icon(
                imageVector = Icons.Rounded.Visibility,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.auth_guest_mode),
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold)
            )
        }
    }
}
