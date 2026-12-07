package io.calcifer.hibi.demo

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun HibiActiveSpace(view: HibiSpacesView) {
    BasicText(view.activeSpace?.let { "Active space: ${view.label(it)}" } ?: "No active space")
}

@Composable
internal fun HibiSpacesScreen(spaces: HibiSpaces, goHome: () -> Unit, signOut: () -> Unit, share: (String) -> Unit) {
    val view = spaces.view
    // The session owns membership and selection; these drafts never enter saved instance state.
    var name by remember(spaces) { mutableStateOf("") }
    var code by remember(spaces) { mutableStateOf("") }
    LaunchedEffect(spaces) { spaces.refreshMemberships() }

    Column(
        modifier = Modifier.fillMaxSize().background(Color(0xFFF5F7FA)).systemBarsPadding().imePadding()
            .verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        BasicText("Spaces", style = TextStyle(fontSize = 28.sp))
        HibiButton("Back to home", true, action = goHome)
        HibiButton("Sign out", true, action = signOut)
        HibiActiveSpace(view)
        HibiButton("Refresh spaces", !view.membershipBusy) { spaces.refreshMemberships() }
        view.membershipMessage?.let { BasicText(it) }
        if (view.membershipBusy) BasicText("Updating memberships…")
        if (view.memberships?.isEmpty() == true) BasicText("You don’t belong to any spaces yet.")
        view.memberships.orEmpty().forEach { space ->
            HibiButton(view.label(space), true, Modifier.testTag("hibi-space-${space.id}")
                .semantics { selected = view.activeId == space.id }) { spaces.select(space.id) }
        }
        view.activeSpace?.let { active ->
            key(active.id) { SelectedSpace(spaces, view, active, share) }
        }
        BasicText("Create a space", style = TextStyle(fontSize = 20.sp))
        SpaceField("Space name", "hibi-space-name", name, { name = it })
        HibiButton("Create space", name.isNotBlank() && !view.membershipBusy) {
            spaces.create(name)
            name = ""
        }
        BasicText("Join a space", style = TextStyle(fontSize = 20.sp))
        SpaceField("Invitation code", "hibi-invite-code", code, { code = it }, sensitive = true)
        BasicText("Confirm to join the space this code was issued for.")
        HibiButton("Confirm acceptance", code.isNotBlank() && !view.membershipBusy) {
            spaces.accept(code)
            code = ""
        }
    }
}

@Composable
private fun SelectedSpace(spaces: HibiSpaces, view: HibiSpacesView, space: HibiSpace, share: (String) -> Unit) {
    var confirmingLeave by remember(spaces, space.id) { mutableStateOf(false) }
    val canManage = !view.spaceBusy && !view.membershipBusy
    BasicText("Space: ${view.label(space)}", style = TextStyle(fontSize = 20.sp))
    HibiButton("Clear selection", true) { spaces.select(null) }
    BasicText("Pending invitations")
    HibiButton("Refresh invitations", canManage) { spaces.refreshInvitations(space.id) }
    HibiButton("Create invitation", canManage) { spaces.issue(space.id) }
    view.spaceMessage?.let { BasicText(it) }
    if (view.spaceBusy) BasicText("Updating space…")
    if (view.invitations?.isEmpty() == true) BasicText("No pending invitations.")
    view.issued?.let { invitation ->
        BasicText("Share only with people you trust. Any eligible Hibi user who isn’t already a member can use this code once before it expires, even if it was forwarded.")
        BasicText(invitation.code)
        HibiButton("Share code", !view.membershipBusy) { spaces.shareCode(space.id, invitation, share) }
        HibiButton("Hide code", true) { spaces.dismissCode() }
    }
    view.invitations.orEmpty().forEach { invite ->
        BasicText("Invitation ${invite.id} · expires ${invite.expiresAt}")
        HibiButton("Revoke invitation", canManage, Modifier.testTag("hibi-revoke-${invite.id}")) {
            spaces.revoke(space.id, invite.id)
        }
    }
    if (confirmingLeave) {
        BasicText("You’ll lose access. If you’re the last member, outstanding invitations will stop working.")
        HibiButton("Confirm leave", canManage) {
            confirmingLeave = false
            spaces.leave(space.id)
        }
        HibiButton("Cancel leave", true) { confirmingLeave = false }
    } else HibiButton("Leave space", canManage) { confirmingLeave = true }
}

@Composable
private fun SpaceField(label: String, tag: String, value: String, update: (String) -> Unit, sensitive: Boolean = false) {
    BasicText(label)
    BasicTextField(
        value = value,
        onValueChange = update,
        singleLine = true,
        keyboardOptions = if (sensitive) KeyboardOptions(keyboardType = KeyboardType.Password) else KeyboardOptions.Default,
        visualTransformation = if (sensitive) PasswordVisualTransformation() else VisualTransformation.None,
        modifier = Modifier.fillMaxWidth().testTag(tag).semantics { contentDescription = label }
            .background(Color.White).padding(12.dp),
    )
}
