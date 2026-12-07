package io.calcifer.hibi.demo

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun HibiScreen(
    session: HibiAuth = HibiSession,
    shareInvite: ((String) -> Unit)? = null,
    openBrowser: (Uri) -> Unit,
) {
    val view = session.view
    val spaces = session.spaces
    var showingSpaces by remember(spaces) { mutableStateOf(false) }
    if (view.signedIn && spaces != null && showingSpaces) {
        val context = LocalContext.current
        val goHome = {
            spaces.dismissCode()
            showingSpaces = false
        }
        BackHandler(onBack = goHome)
        HibiSpacesScreen(spaces, goHome, session::signOut, shareInvite ?: { code ->
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, code)
            context.startActivity(Intent.createChooser(send, "Share Hibi invitation"))
        })
        return
    }
    Column(
        modifier = Modifier.fillMaxSize().background(Color(0xFFF5F7FA)).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        BasicText("Hibi", style = TextStyle(color = Color(0xFF18212C), fontSize = 28.sp))
        when {
            view.signedIn -> {
                BasicText("Signed in")
                HibiButton(if (view.busy) "Loading server time…" else "Get server time", !view.busy, action = session::loadTime)
                HibiButton("Sign out", true, action = session::signOut)
                view.timestamp?.let { BasicText(it) }
                spaces?.let {
                    HibiActiveSpace(it.view)
                    HibiButton("Spaces", true) { showingSpaces = true }
                }
            }
            view.pending -> HibiButton("Cancel sign-in", true, action = session::cancelBrowser)
            view.restoring -> {
                BasicText("Restoring session…")
                HibiButton("Sign out", true, action = session::signOut)
            }
            view.clearing -> BasicText("Clearing saved session…")
            view.busy -> BasicText("Signing in…")
            else -> HibiButton("Sign in", true) { session.startBrowser(openBrowser) }
        }
        view.message?.let { BasicText(it) }
    }
}

@Composable
internal fun HibiButton(label: String, enabled: Boolean, modifier: Modifier = Modifier, action: () -> Unit) {
    BasicText(label, modifier.background(Color(if (enabled) 0xFFDCEAF8 else 0xFFE2E5E8))
        .clickable(enabled = enabled, role = Role.Button, onClick = action).padding(12.dp))
}
