package com.mewsono.midnightbackup

import android.content.Context
import androidx.annotation.WorkerThread
import com.google.android.gms.auth.GoogleAuthUtil
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInClient
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.Scope

/**
 * Google Sign-In + OAuth access tokens for the Drive REST API.
 *
 * Scope: `drive.file` only. With this scope the app can access only files it
 * created itself — i.e. our "AutoBackup" folder — never the rest of the
 * user's Drive. That is both the private and the battery-friendly choice.
 */
object Auth {

    const val DRIVE_FILE_SCOPE = "https://www.googleapis.com/auth/drive.file"
    private const val TOKEN_SCOPE = "oauth2:https://www.googleapis.com/auth/drive.file"

    fun signInClient(context: Context): GoogleSignInClient {
        val options = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestEmail()
            .requestScopes(Scope(DRIVE_FILE_SCOPE))
            .build()
        return GoogleSignIn.getClient(context, options)
    }

    /** Email of the account Google Play services thinks is signed in, if any. */
    fun signedInAccountName(context: Context): String? {
        return try {
            GoogleSignIn.getLastSignedInAccount(context)?.account?.name
        } catch (e: Exception) {
            // Play services hiccups must never crash the UI.
            null
        }
    }

    /**
     * Fetches (and Play services caches/refreshes) an OAuth access token.
     * BLOCKING call — must run on a background thread, never the main thread.
     */
    @WorkerThread
    fun accessToken(context: Context, accountName: String): String =
        GoogleAuthUtil.getToken(context.applicationContext, accountName, TOKEN_SCOPE)
}
