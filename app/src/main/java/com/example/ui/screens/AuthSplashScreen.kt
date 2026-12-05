package com.example.ui.screens

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.TextButton
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.credentials.CredentialManager
import com.example.R
import com.example.auth.attemptAutoSignIn
import com.example.auth.onGoogleSignInClicked
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.LocalTokyoTokens
import com.google.firebase.auth.FirebaseUser

@Composable
fun AuthSplashScreen(
    currentUser: FirebaseUser?,
    initialOperatorName: String,
    onConfirmAndBoot: (operatorName: String, user: FirebaseUser) -> Unit,
    modifier: Modifier = Modifier,
    onOpenPrivateRoom: (() -> Unit)? = null
) {
    val tokens = LocalTokyoTokens.current
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val credentialManager = remember(context) { CredentialManager.create(context) }

    var operatorName by rememberSaveable(initialOperatorName) {
        mutableStateOf(initialOperatorName.ifBlank { "Josh" })
    }
    var isAuthenticating by remember { mutableStateOf(false) }
    var checkingAutoSignIn by remember { mutableStateOf(currentUser == null) }
    var authError by remember { mutableStateOf<String?>(null) }

    // Attempt silent auto sign-in on first launch if no active Firebase session
    LaunchedEffect(Unit) {
        if (currentUser == null) {
            attemptAutoSignIn(
                context = context,
                credentialManager = credentialManager,
                onAuthSuccess = {
                    checkingAutoSignIn = false
                    authError = null
                },
                onUnauthenticated = {
                    checkingAutoSignIn = false
                },
                scope = coroutineScope
            )
        } else {
            checkingAutoSignIn = false
        }
    }

    val launchSignIn: () -> Unit = {
        val cleanName = operatorName.trim().ifBlank { "Josh" }
        if (currentUser != null) {
            onConfirmAndBoot(cleanName, currentUser)
        } else {
            isAuthenticating = true
            authError = null
            onGoogleSignInClicked(
                context = context,
                credentialManager = credentialManager,
                onAuthSuccess = { user ->
                    isAuthenticating = false
                    if (user != null) {
                        onConfirmAndBoot(cleanName, user)
                    } else {
                        authError = "Google sign-in completed without a user profile."
                    }
                },
                onAuthError = { err ->
                    isAuthenticating = false
                    authError = err
                },
                onAuthCancelled = {
                    isAuthenticating = false
                },
                scope = coroutineScope
            )
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.radialGradient(
                    colors = listOf(
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.16f),
                        MaterialTheme.colorScheme.background
                    )
                )
            )
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(18.dp),
            modifier = Modifier.widthIn(max = 440.dp)
        ) {
            JarvisBootEmblem(
                primaryColor = MaterialTheme.colorScheme.primary,
                accentColor = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.size(144.dp)
            )

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = stringResource(R.string.splash_title),
                    style = MaterialTheme.typography.headlineSmall,
                    fontFamily = JetBrainsMonoFamily,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.splash_subtitle),
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = JetBrainsMonoFamily,
                    color = MaterialTheme.colorScheme.secondary,
                    textAlign = TextAlign.Center
                )
            }

            Surface(
                color = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(tokens.cornerRadiusDp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, tokens.borderBright, RoundedCornerShape(tokens.cornerRadiusDp))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    RowTextWithIcon(
                        icon = Icons.Filled.RecordVoiceOver,
                        text = "Sign in to chat with your computers and Jarvis AI.",
                        tint = MaterialTheme.colorScheme.primary
                    )

                    OutlinedTextField(
                        value = operatorName,
                        onValueChange = { operatorName = it },
                        label = { Text(stringResource(R.string.splash_name_label)) },
                        placeholder = { Text(stringResource(R.string.splash_name_placeholder)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { launchSignIn() }),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = MaterialTheme.colorScheme.primary,
                            unfocusedBorderColor = tokens.border,
                            focusedContainerColor = tokens.consoleSurface,
                            unfocusedContainerColor = tokens.consoleSurface
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("splash_name_input")
                    )

                    if (currentUser != null) {
                        Surface(
                            color = tokens.online.copy(alpha = 0.12f),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .border(1.dp, tokens.online.copy(alpha = 0.4f), RoundedCornerShape(10.dp))
                        ) {
                            androidx.compose.foundation.layout.Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.AccountCircle,
                                    contentDescription = null,
                                    tint = tokens.online,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = "Signed in as ${currentUser.email ?: currentUser.displayName ?: "Google Account"}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }

                    if (!authError.isNullOrBlank()) {
                        Text(
                            text = authError.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }

                    Button(
                        onClick = launchSignIn,
                        enabled = !isAuthenticating && !checkingAutoSignIn && operatorName.isNotBlank(),
                        contentPadding = PaddingValues(vertical = 15.dp, horizontal = 18.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .minimumInteractiveComponentSize()
                            .testTag(if (currentUser != null) "splash_continue_button" else "splash_signin_button")
                    ) {
                        if (isAuthenticating || checkingAutoSignIn) {
                            CircularProgressIndicator(
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(if (checkingAutoSignIn) "Checking session…" else "Signing in…")
                        } else {
                            Icon(
                                imageVector = Icons.Filled.Bolt,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = if (currentUser != null) {
                                    stringResource(R.string.splash_continue_cta, operatorName.trim().ifBlank { "Josh" })
                                } else {
                                    stringResource(R.string.splash_signin_cta)
                                },
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                    onOpenPrivateRoom?.let { openRoom ->
                        TextButton(onClick = openRoom, modifier = Modifier.fillMaxWidth()) {
                            Text("Open private room")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RowTextWithIcon(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    text: String,
    tint: Color
) {
    androidx.compose.foundation.layout.Row(
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier
                .padding(top = 2.dp)
                .size(18.dp)
        )
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun JarvisBootEmblem(
    primaryColor: Color,
    accentColor: Color,
    modifier: Modifier = Modifier
) {
    val transition = rememberInfiniteTransition(label = "jarvisSplash")
    val outerAngle by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(9000, easing = LinearEasing), RepeatMode.Restart),
        label = "outerRotation"
    )
    val innerAngle by transition.animateFloat(
        initialValue = 360f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(tween(5500, easing = LinearEasing), RepeatMode.Restart),
        label = "innerRotation"
    )
    val pulse by transition.animateFloat(
        initialValue = 0.72f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(tween(1500), RepeatMode.Reverse),
        label = "corePulse"
    )

    Canvas(modifier = modifier) {
        val center = Offset(size.width / 2f, size.height / 2f)
        val maxR = size.minDimension / 2f

        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(primaryColor.copy(alpha = 0.28f * pulse), Color.Transparent),
                center = center,
                radius = maxR
            ),
            radius = maxR,
            center = center
        )

        drawArc(
            color = primaryColor.copy(alpha = 0.85f),
            startAngle = outerAngle,
            sweepAngle = 110f,
            useCenter = false,
            style = Stroke(width = 4.dp.toPx(), cap = StrokeCap.Round)
        )
        drawArc(
            color = accentColor.copy(alpha = 0.7f),
            startAngle = outerAngle + 180f,
            sweepAngle = 95f,
            useCenter = false,
            style = Stroke(width = 4.dp.toPx(), cap = StrokeCap.Round)
        )

        val inset = maxR * 0.22f
        drawArc(
            color = accentColor,
            startAngle = innerAngle,
            sweepAngle = 140f,
            useCenter = false,
            topLeft = Offset(inset, inset),
            size = androidx.compose.ui.geometry.Size(size.width - inset * 2f, size.height - inset * 2f),
            style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round)
        )

        drawCircle(
            color = primaryColor.copy(alpha = pulse),
            radius = maxR * 0.20f,
            center = center
        )
    }
}
