package wherevercode.agent.ui

import android.content.Context
import android.view.View
import android.webkit.WebView

/** 363 narrowed to gemini only: seat WebView reports its window
 *  as visible so Chromium keeps the page visible after the
 *  Activity stops (screen off). Doubao proven on 362, untouched. */
class SeatWebView(context: Context) : WebView(context) {
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(View.VISIBLE)
    }
}
