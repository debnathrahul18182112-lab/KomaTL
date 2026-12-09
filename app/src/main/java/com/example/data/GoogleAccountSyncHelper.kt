package com.example.data

import android.content.Context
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

/**
 * 1-Tap Native Android Google Account Picker via Jetpack Credential Manager.
 * Uses the exact same GOOGLE_WEB_CLIENT_ID as KomaVault so both apps share one identity.
 */
object GoogleAccountSyncHelper {

    suspend fun signInWithGoogle(
        activityContext: Context
    ): Result<SignedInGoogleAccount> {
        return try {
            val credentialManager = CredentialManager.create(activityContext)
            val googleIdOption = GetGoogleIdOption.Builder()
                .setServerClientId(BuildConfig.GOOGLE_WEB_CLIENT_ID)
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
                Result.success(
                    SignedInGoogleAccount(
                        email = tokenCredential.id,
                        displayName = tokenCredential.displayName ?: tokenCredential.id.substringBefore("@"),
                        photoUrl = tokenCredential.profilePictureUri?.toString().orEmpty(),
                        idToken = tokenCredential.idToken
                    )
                )
            } else {
                Result.failure(IllegalStateException("Unexpected credential type returned by Google."))
            }
        } catch (_: GetCredentialCancellationException) {
            Result.failure(IllegalStateException("Google Sign-In was canceled."))
        } catch (_: NoCredentialException) {
            Result.failure(
                IllegalStateException(
                    "No Google account found on this device. Please add a Google account in Android Settings."
                )
            )
        } catch (e: GetCredentialException) {
            Result.failure(
                IllegalStateException(
                    e.errorMessage?.toString()
                        ?: e.message
                        ?: "Google Sign-In failed. Please try again."
                )
            )
        } catch (e: Throwable) {
            Result.failure(IllegalStateException(e.message ?: "Google Sign-In could not start."))
        }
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
