package com.nhakhoaquangninh.telesales

import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.ui.NavDisplay
import com.nhakhoaquangninh.telesales.data.local.TokenManager
import com.nhakhoaquangninh.telesales.ui.auth.LoginScreen
import com.nhakhoaquangninh.telesales.ui.auth.OtpVerifyScreen
import com.nhakhoaquangninh.telesales.ui.main.MainScreen

@Composable
fun MainNavigation(needsLocationSetup: Boolean, onRequestLocationSetup: () -> Unit,
                   reviewRequested: Boolean, onReviewOpened: () -> Unit) {
    val context = LocalContext.current
    val tokenManager = TokenManager.getInstance(context)

    // Nếu đã đăng nhập thành công (có Token) -> Mở thẳng Main, ngược lại mở Login
    val startKey = if (tokenManager.isLoggedIn()) Main else Login
    val backStack = rememberNavBackStack(startKey)

    NavDisplay(
        backStack = backStack,
        onBack = { backStack.removeLastOrNull() },
        entryProvider =
            entryProvider {
                entry<Login> {
                    LoginScreen(
                        onRequestOtpSuccess = { userId ->
                            backStack.add(OtpVerify(userId))
                        },
                        modifier = Modifier.safeDrawingPadding()
                    )
                }
                entry<OtpVerify> { key ->
                    OtpVerifyScreen(
                        userId = key.userId,
                        onVerifySuccess = {
                            TelesalesForegroundService.startService(context)
                            backStack.clear()   // Clear auth stack (Login & OtpVerify)
                            backStack.add(Main) // Set Main as root
                        },
                        onBackToLogin = {
                            backStack.removeLastOrNull()
                        },
                        modifier = Modifier.safeDrawingPadding()
                    )
                }
                entry<Main> {
                    MainScreen(
                        needsLocationSetup = needsLocationSetup,
                        onRequestLocationSetup = onRequestLocationSetup,
                        reviewRequested = reviewRequested,
                        onReviewOpened = onReviewOpened,
                        onLogout = {
                            val userId = tokenManager.getUserId()
                            tokenManager.clearSession()
                            val intent = android.content.Intent(
                                context,
                                TelesalesForegroundService::class.java
                            )
                            context.stopService(intent)
                            if (userId != -1) {
                                androidx.work.WorkManager.getInstance(context)
                                    .cancelAllWorkByTag("owner_$userId")
                            }
                            backStack.clear()
                            backStack.add(Login)
                        },
                        modifier = Modifier.safeDrawingPadding()
                    )
                }
            },
    )
}
