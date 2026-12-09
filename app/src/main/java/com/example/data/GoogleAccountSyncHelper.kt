package com.example.data

import android.accounts.AccountManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import com.example.BuildConfig
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import java.security.MessageDigest

data class SignedInGoogleAccount(
    val email: String,
    val displayName: String,
    val photoUrl: String,
    val idToken: String
)

data class SigningFingerprints(
    val sha1: String,
    val sha256: String
)

sealed interface GoogleSignInOutcome {
    data class Success(val account: SignedInGoogleAccount) : GoogleSignInOutcome
    data object Canceled : GoogleSignInOutcome
    data object FallbackToAccountPicker : GoogleSignInOutcome
}

/**
 * 1-Tap Native Android Google Sign-In via Jetpack Credential Manager, with seamless automatic
 * fallback to Android's zero-permission system AccountManager Google account chooser whenever
 * Credential Manager throws NoCredentialException / GetCredentialException (e.g. unregistered
 * client ID for com.rahuldebnath.komatl) instead of showing a misleading error alert.
 */
object GoogleAccountSyncHelper {

    suspend fun signInWithGoogle(
        activityContext: Context
    ): GoogleSignInOutcome {
        val clientId = BuildConfig.GOOGLE_WEB_CLIENT_ID.trim()
        if (clientId.isEmpty()) {
            return GoogleSignInOutcome.FallbackToAccountPicker
        }

        return try {
            val credentialManager = CredentialManager.create(activityContext)
            val googleIdOption = GetGoogleIdOption.Builder()
                .setServerClientId(clientId)
                .setFilterByAuthorizedAccounts(false)
                .setAutoSelectEnabled(false)
                .build()

            val request = GetCredentialRequest.Builder()
                .addCredentialOption(googleIdOption)
                .build()

            val response = credentialManager.getCredential(
                context = activityContext,
                request = request
            )

            val credential = response.credential
            if (credential is CustomCredential &&
                credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
            ) {
                val tokenCredential = GoogleIdTokenCredential.createFrom(credential.data)
                GoogleSignInOutcome.Success(
                    SignedInGoogleAccount(
                        email = tokenCredential.id,
                        displayName = tokenCredential.displayName ?: tokenCredential.id.substringBefore("@"),
                        photoUrl = tokenCredential.profilePictureUri?.toString().orEmpty(),
                        idToken = tokenCredential.idToken
                    )
                )
            } else {
                GoogleSignInOutcome.FallbackToAccountPicker
            }
        } catch (_: GetCredentialCancellationException) {
            GoogleSignInOutcome.Canceled
        } catch (_: NoCredentialException) {
            // Never show a misleading "No Google account found" error — fall back cleanly to system chooser
            GoogleSignInOutcome.FallbackToAccountPicker
        } catch (_: GetCredentialException) {
            GoogleSignInOutcome.FallbackToAccountPicker
        } catch (_: Throwable) {
            GoogleSignInOutcome.FallbackToAccountPicker
        }
    }

    /**
     * Zero-permission Android system Google account picker intent.
     */
    fun createSystemGoogleAccountPickerIntent(): Intent {
        return AccountManager.newChooseAccountIntent(
            null,
            null,
            arrayOf("com.google"),
            null,
            null,
            null,
            null
        )
    }

    suspend fun signOut(context: Context) {
        runCatching {
            CredentialManager.create(context).clearCredentialState(ClearCredentialStateRequest())
        }
    }

    @Suppress("DEPRECATION")
    fun readSigningFingerprints(context: Context): SigningFingerprints {
        val certBytes = runCatching {
            val pm = context.packageManager
            val pkg = context.packageName
            val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
                val signingInfo = info.signingInfo
                if (signingInfo == null) null
                else if (signingInfo.hasMultipleSigners()) signingInfo.apkContentsSigners
                else signingInfo.signingCertificateHistory
            } else {
                pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES).signatures
            }
            signatures?.firstOrNull()?.toByteArray()
        }.getOrNull()

        if (certBytes == null) {
            return SigningFingerprints(sha1 = "Unavailable", sha256 = "Unavailable")
        }

        fun digestHex(algorithm: String): String =
            MessageDigest.getInstance(algorithm)
                .digest(certBytes)
                .joinToString(":") { "%02X".format(it) }

        return SigningFingerprints(
            sha1 = digestHex("SHA-1"),
            sha256 = digestHex("SHA-256")
        )
    }
}
