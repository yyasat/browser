package com.shixu.minibrowser.web

import android.annotation.SuppressLint
import android.content.Context
import android.view.KeyEvent
import android.webkit.WebView

/**
 * WebView that reports the Back key before the input method consumes it.
 *
 * On Android 10 and below the app only learns the keyboard is gone after the IME has
 * already started hiding, so the reserved space lags behind. Back is the usual way the
 * keyboard is dismissed; reacting to it here lets the page grow back in step with the IME.
 */
@SuppressLint("ViewConstructor")
class MalWebView(
    context: Context,
    private val onImeBackPressed: () -> Unit
) : WebView(context) {

    override fun onKeyPreIme(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_DOWN) {
            onImeBackPressed()
        }
        return super.onKeyPreIme(keyCode, event)
    }
}
