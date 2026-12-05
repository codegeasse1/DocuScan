package com.docuscan.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import com.docuscan.app.scan.BitmapUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private lateinit var vm: DocViewModel

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        A11y.init(this)
        vm = ViewModelProvider(this)[DocViewModel::class.java]
        enableEdgeToEdge()
        setContent {
            App(vm = vm)
        }
        handleShareIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.action == Intent.ACTION_SEND) {
            @Suppress("DEPRECATION")
            val uri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM) ?: return
            lifecycleScope.launch {
                val bmp = withContext(Dispatchers.IO) {
                    BitmapUtil.loadFromUri(this@MainActivity, uri, DocViewModel.MAX_IMPORT_DIM)
                }
                if (bmp != null) vm.addBitmap(bmp)
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Accessibility Mode: the hardware volume keys act as the shutter.
        if (A11y.active) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN -> {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                        A11y.captureHandler?.invoke()
                    }
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        A11y.shutdown()
        super.onDestroy()
    }
}
