package io.calcifer.hibi.demo

import android.content.Context
import android.text.format.DateUtils
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.sp
import java.time.Instant
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal enum class HibiSpaceAction(val label: String, val tag: String, val scoped: Boolean = false) {
    Create("New space", "hibi-space-create"),
    Join("Accept invitation", "hibi-space-join"),
    Invite("Invite someone", "hibi-space-invite", scoped = true),
    Invitations("Pending invitations", "hibi-space-invitations", scoped = true),
    Leave("Leave space", "hibi-space-leave", scoped = true),
}

/** Each opening captures its own target. Never resolve a submit against a different active space. */
internal class HibiSpaceDialog(val action: HibiSpaceAction, val spaceId: String?, val spaceLabel: String?)

@Composable
internal fun HibiSpaceActionDialog(
    dialog: HibiSpaceDialog,
    spaces: HibiSpaces,
    share: (String) -> Unit,
    onDismiss: () -> Unit,
    onAdded: (String) -> Unit,
) {
    val action = dialog.action
    val id = dialog.spaceId
    val view = spaces.view
    val colors = hibiColors()
    val canUpdateSpace = !view.spaceBusy && !view.membershipBusy
    val managesInvitations = action == HibiSpaceAction.Invite || action == HibiSpaceAction.Invitations
    // A draft belongs to this opening only; invitation codes never enter saved instance state.
    var draft by remember { mutableStateOf("") }
    var submitted by remember { mutableStateOf(false) }
    var submissionError by remember { mutableStateOf<String?>(null) }
    if (action == HibiSpaceAction.Invite) {
        // Also invalidate codes if the host is disposed without an explicit dialog dismissal.
        DisposableEffect(spaces, dialog) { onDispose(spaces::dismissCode) }
    }
    val hasTarget = id != null && view.activeSpace?.id == id
    val invitationsScope = if (action == HibiSpaceAction.Invitations && hasTarget) {
        key(spaces, dialog) { rememberCoroutineScope() }
    } else null
    var refreshingInvitations by remember(invitationsScope) { mutableStateOf(false) }
    fun reloadInvitations(userInitiated: Boolean) {
        val scope = invitationsScope ?: return
        val target = id ?: return
        val current = spaces.view
        if (!scope.isActive || refreshingInvitations || current.activeSpace?.id != target ||
            current.spaceBusy || (userInitiated && current.membershipBusy)
        ) return
        refreshingInvitations = userInitiated
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                spaces.reloadInvitations(target)
            } finally {
                refreshingInvitations = false
            }
        }
    }
    val refresh = if (invitationsScope != null) {
        // Keep the open-time sync, unless selection or another operation is already doing the work.
        LaunchedEffect(invitationsScope) { reloadInvitations(userInitiated = false) }
        HibiDialogRefresh(enabled = canUpdateSpace, refreshing = refreshingInvitations) {
            reloadInvitations(userInitiated = true)
        }
    } else null

    val creating = action == HibiSpaceAction.Create
    val confirm = when (action) {
        HibiSpaceAction.Create, HibiSpaceAction.Join -> HibiDialogAction(
            if (creating) "Create space" else "Confirm acceptance", enabled = draft.isNotBlank() && !view.membershipBusy,
        ) {
            submitted = true
            submissionError = null
            if (creating) spaces.create(draft, onAdded) { submissionError = it }
            else spaces.accept(draft, onAdded) { submissionError = it }
        }
        HibiSpaceAction.Invite -> if (!hasTarget || id == null) null else {
            val issued = view.issued
            if (issued == null) HibiDialogAction("Create invitation", enabled = canUpdateSpace) {
                submitted = true
                spaces.issue(id)
            } else HibiDialogAction("Share code", enabled = !view.membershipBusy) { spaces.shareCode(id, issued, share) }
        }
        HibiSpaceAction.Invitations -> null
        HibiSpaceAction.Leave -> if (!hasTarget || id == null) null else HibiDialogAction(
            "Confirm leave", enabled = canUpdateSpace, variant = HibiButtonVariant.DangerPrimary,
        ) {
            submitted = true
            spaces.leave(id, onDismiss)
        }
    }
    HibiDialog(
        title = action.label,
        colors = colors,
        context = dialog.spaceLabel?.let { "Space: $it" },
        onDismiss = {
            invitationsScope?.cancel()
            onDismiss()
        },
        dismissLabel = if (managesInvitations) "Close" else "Cancel",
        dismissEnabled = managesInvitations || !submitted || !view.membershipBusy,
        primaryAction = confirm,
        refresh = refresh,
    ) {
        if (action.scoped && !hasTarget) {
            val message = if (view.memberships.orEmpty().any { it.id == id }) "This space is no longer selected."
                else "You no longer have access to this space."
            HibiStatus(message, colors, isError = true)
            return@HibiDialog
        }
        when (action) {
            HibiSpaceAction.Create, HibiSpaceAction.Join -> {
                if (creating) {
                    HibiField("Space name", "hibi-space-name", draft, { draft = it }, colors, enabled = !view.membershipBusy)
                } else {
                    HibiField("Invitation code", "hibi-invite-code", draft, { draft = it }, colors,
                        enabled = !view.membershipBusy,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                        visualTransformation = PasswordVisualTransformation())
                    BodyText("Confirm to join the space this code was issued for.", colors)
                }
                if (submitted) {
                    if (view.membershipBusy) HibiStatus("Updating memberships…", colors)
                    else submissionError?.let { HibiStatus(it, colors, isError = true) }
                }
            }
            HibiSpaceAction.Invite -> {
                val issued = view.issued
                if (view.spaceBusy) HibiStatus(if (submitted) "Creating invitation…" else "Updating space…", colors)
                else if (submitted) view.spaceMessage?.let { HibiStatus(it, colors, isError = true) }
                if (issued == null) {
                    BodyText("Create a one-time invitation code to share with someone you trust.", colors)
                } else {
                    BodyText("Share only with people you trust. Any eligible Hibi user who isn’t already a member can use this code once before it expires, even if it was forwarded.", colors)
                    BasicText(issued.code, style = hibiTitleStyle(colors).copy(fontSize = 18.sp, lineHeight = 24.sp))
                    HibiButton("Hide code", colors, variant = HibiButtonVariant.Quiet, onClick = spaces::dismissCode)
                }
            }
            HibiSpaceAction.Invitations -> {
                val target = checkNotNull(id)
                if (!refreshingInvitations) {
                    if (view.spaceBusy) HibiStatus("Updating invitations…", colors)
                    else view.spaceMessage?.let {
                        HibiStatus(it, colors, isError = true)
                        HibiButton("Retry", colors, Modifier.testTag("hibi-invitations-retry"),
                            variant = HibiButtonVariant.Quiet, enabled = canUpdateSpace) {
                            reloadInvitations(userInitiated = true)
                        }
                    }
                }
                if (view.invitations?.isEmpty() == true) BodyText("No pending invitations.", colors)
                val context = LocalContext.current
                view.invitations.orEmpty().forEachIndexed { index, invite ->
                    key(invite.id) {
                        BodyText("Invitation ${index + 1} · Expires ${invitationExpiry(context, invite.expiresAt)}", colors)
                        HibiButton("Revoke invitation", colors, Modifier.testTag("hibi-revoke-${invite.id}"),
                            variant = HibiButtonVariant.Danger, enabled = canUpdateSpace) { spaces.revoke(target, invite.id) }
                    }
                }
            }
            HibiSpaceAction.Leave -> {
                BodyText("You’ll lose access. If you’re the last member, outstanding invitations will stop working.", colors)
                if (submitted) {
                    if (view.membershipBusy) HibiStatus("Leaving space…", colors)
                    else view.spaceMessage?.let { HibiStatus(it, colors, isError = true) }
                }
            }
        }
    }
}

private fun invitationExpiry(context: Context, expiresAt: String): String {
    val millis = runCatching { Instant.parse(expiresAt).toEpochMilli() }.getOrNull() ?: return expiresAt
    return DateUtils.formatDateTime(context, millis,
        DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_SHOW_TIME)
}
