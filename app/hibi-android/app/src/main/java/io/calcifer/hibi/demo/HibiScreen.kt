package io.calcifer.hibi.demo

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun HibiScreen(session: HibiAuth = HibiSession, openBrowser: (Uri) -> Unit) {
    val view = session.view
    Column(
        modifier = Modifier.fillMaxSize().background(Color(0xFFF5F7FA)).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        BasicText("Hibi", style = TextStyle(color = Color(0xFF18212C), fontSize = 28.sp))
        when {
            view.signedIn -> {
                BasicText("Signed in")
                HibiButton(if (view.busy) "Loading server time…" else "Get server time", !view.busy, session::loadTime)
                HibiButton("Sign out", true, session::signOut)
                view.timestamp?.let { BasicText(it) }
            }
            view.pending -> HibiButton("Cancel sign-in", true, session::cancelBrowser)
            view.restoring -> {
                BasicText("Restoring session…")
                HibiButton("Sign out", true, session::signOut)
            }
            view.clearing -> BasicText("Clearing saved session…")
            view.busy -> BasicText("Signing in…")
            else -> HibiButton("Sign in", true) { session.startBrowser(openBrowser) }
        }
        view.message?.let { BasicText(it) }
    }
}

@Composable
private fun HibiButton(label: String, enabled: Boolean, action: () -> Unit) {
    BasicText(label, Modifier.background(Color(0xFFDCEAF8)).clickable(enabled = enabled, role = Role.Button, onClick = action).padding(12.dp))
}
