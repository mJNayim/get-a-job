package com.getajob.tracker

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.mutableStateOf
import androidx.fragment.app.FragmentActivity
import com.getajob.tracker.ui.MainScreen
import com.getajob.tracker.worker.ScanNotifier

class MainActivity : FragmentActivity() {

    private val sharedDocumentUri = mutableStateOf<Uri?>(null)
    private val sharedSmsText = mutableStateOf<String?>(null)
    private val openDestinationExtra = mutableStateOf<String?>(null)
    private val openPostIdExtra = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleIncomingIntent(intent, isFreshLaunch = savedInstanceState == null)
        val container = (application as GetAJobApp).container
        setContent {
            MainScreen(
                container = container,
                sharedDocumentUri = sharedDocumentUri.value,
                onSharedDocumentConsumed = { sharedDocumentUri.value = null },
                sharedSmsText = sharedSmsText.value,
                onSharedSmsConsumed = { sharedSmsText.value = null },
                openDestinationExtra = openDestinationExtra.value,
                onOpenDestinationConsumed = { openDestinationExtra.value = null },
                openPostIdExtra = openPostIdExtra.value,
                onOpenPostIdConsumed = { openPostIdExtra.value = null }
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent, isFreshLaunch = true)
    }

    private fun handleIncomingIntent(intent: Intent?, isFreshLaunch: Boolean) {
        if (intent == null || !isFreshLaunch) return
        intent.getStringExtra(ScanNotifier.EXTRA_OPEN_DESTINATION)?.let { dest ->
            openDestinationExtra.value = dest
            // Clear consumed extra so rotation or activity recreation never replays navigation.
            intent.removeExtra(ScanNotifier.EXTRA_OPEN_DESTINATION)
        }
        intent.getStringExtra(ScanNotifier.EXTRA_OPEN_POST_ID)?.takeIf { it.isNotBlank() }?.let { postId ->
            openPostIdExtra.value = postId
            intent.removeExtra(ScanNotifier.EXTRA_OPEN_POST_ID)
        }
        if (intent.action != Intent.ACTION_SEND) return

        // Handle explicit SMS text sharing (e.g. Teletalk 16222 password SMS) without broad SMS perms.
        val mime = intent.type.orEmpty()
        if (mime.startsWith("text/plain")) {
            val text = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()?.takeIf { it.isNotEmpty() }
            if (text != null) {
                sharedSmsText.value = text
                return
            }
        }

        val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        } ?: return
        sharedDocumentUri.value = uri
    }
}
