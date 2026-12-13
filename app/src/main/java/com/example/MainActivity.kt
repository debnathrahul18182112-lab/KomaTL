package com.example

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.example.remote.EclipseRemoteManager
import com.example.ui.IncomingChapterRequest
import com.example.ui.KomaApp

class MainActivity : ComponentActivity() {

    private var pendingIncomingChapter by mutableStateOf<IncomingChapterRequest?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )

        EclipseRemoteManager.init(applicationContext)

        if (savedInstanceState == null) {
            handleIncomingIntent(intent)
        }

        setContent {
            KomaApp(
                incomingRequest = pendingIncomingChapter,
                onConsumeIncomingRequest = { consumedId ->
                    if (pendingIncomingChapter?.id == consumedId) {
                        pendingIncomingChapter = null
                    }
                }
            )
        }
    }

    override fun onResume() {
        super.onResume()
        EclipseRemoteManager.refresh(applicationContext)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        val action = intent.action ?: return
        val supported = action == ACTION_IMPORT_FOR_TRANSLATION ||
            action == Intent.ACTION_SEND ||
            action == Intent.ACTION_VIEW
        if (!supported) return

        val uri = extractIncomingUri(intent) ?: return
        val title = intent.getStringExtra(EXTRA_CHAPTER_TITLE)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: intent.getStringExtra(Intent.EXTRA_TITLE)?.trim()?.takeIf { it.isNotEmpty() }
            ?: intent.getStringExtra(Intent.EXTRA_SUBJECT)?.trim()?.takeIf { it.isNotEmpty() }

        pendingIncomingChapter = IncomingChapterRequest(
            id = System.nanoTime(),
            uri = uri,
            chapterTitle = title
        )
    }

    @Suppress("DEPRECATION")
    private fun extractIncomingUri(intent: Intent): Uri? {
        intent.data?.let { return it }
        val streamUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri
        }
        if (streamUri != null) return streamUri
        val clip = intent.clipData
        if (clip != null && clip.itemCount > 0) {
            clip.getItemAt(0)?.uri?.let { return it }
        }
        return null
    }

    companion object {
        const val ACTION_IMPORT_FOR_TRANSLATION =
            "com.rahuldebnath.komatl.ACTION_IMPORT_FOR_TRANSLATION"
        const val EXTRA_CHAPTER_TITLE = "chapter_title"
    }
}
