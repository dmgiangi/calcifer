package io.calcifer.hibi.demo

import android.icu.text.DateIntervalFormat
import android.icu.util.DateInterval
import android.text.format.DateFormat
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.sp
import java.text.FieldPosition
import java.time.Instant
import java.util.Locale
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal enum class HibiSpaceAction(val labelKey: String, val tag: String, val scoped: Boolean = false) {
    Create("spaces.new", "hibi-space-create"),
    Join("invitations.accept", "hibi-space-join"),
    Invite("invitations.invite", "hibi-space-invite", scoped = true),
    Invitations("invitations.pending", "hibi-space-invitations", scoped = true),
    Leave("spaces.leave", "hibi-space-leave", scoped = true),
}

/** Each opening captures its own target. Never resolve a submit against a different active space. */
internal class HibiSpaceDialog(val action: HibiSpaceAction, val spaceId: String?, val spaceLabel: HibiSpaceLabel?)

@Composable
internal fun hibiSpaceLabel(label: HibiSpaceLabel): String =
    // Put the distinction first so it remains visible when a name is truncated in the wheel.
    if (label.position == null) label.name
    else hibiText("spaces.numbered_name", "position" to label.position, "name" to label.name)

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
    var submissionError by remember { mutableStateOf<HibiMessage?>(null) }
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
            hibiText(if (creating) "spaces.create" else "invitations.confirm_accept"),
            enabled = draft.isNotBlank() && !view.membershipBusy,
        ) {
            submitted = true
            submissionError = null
            if (creating) spaces.create(draft, onAdded) { submissionError = it }
            else spaces.accept(draft, onAdded) { submissionError = it }
        }
        HibiSpaceAction.Invite -> if (!hasTarget) null else {
            val issued = view.issued
            if (issued == null) HibiDialogAction(hibiText("invitations.create"), enabled = canUpdateSpace) {
                submitted = true
                spaces.issue(id)
            } else HibiDialogAction(hibiText("invitations.share_code"), enabled = !view.membershipBusy) {
                spaces.shareCode(id, issued, share)
            }
        }
        HibiSpaceAction.Invitations -> null
        HibiSpaceAction.Leave -> if (!hasTarget) null else HibiDialogAction(
            hibiText("spaces.confirm_leave"), enabled = canUpdateSpace, variant = HibiButtonVariant.DangerPrimary,
        ) {
            submitted = true
            spaces.leave(id, onDismiss)
        }
    }
    HibiDialog(
        title = hibiText(action.labelKey),
        colors = colors,
        context = dialog.spaceLabel?.let { label ->
            if (label.position == null) hibiText("spaces.dialog_name", "name" to label.name)
            else hibiText("spaces.dialog_numbered_name", "position" to label.position, "name" to label.name)
        },
        onDismiss = {
            invitationsScope?.cancel()
            onDismiss()
        },
        dismissLabel = hibiText(if (managesInvitations) "common.close" else "common.cancel"),
        dismissEnabled = managesInvitations || !submitted || !view.membershipBusy,
        primaryAction = confirm,
        refresh = refresh,
    ) {
        if (action.scoped && !hasTarget) {
            val messageKey = if (view.memberships.orEmpty().any { it.id == id }) "spaces.error.not_selected"
                else "spaces.error.no_access"
            HibiStatus(hibiText(messageKey), colors, isError = true)
            return@HibiDialog
        }
        when (action) {
            HibiSpaceAction.Create, HibiSpaceAction.Join -> {
                if (creating) {
                    HibiField(hibiText("spaces.name"), "hibi-space-name", draft, { draft = it }, colors,
                        enabled = !view.membershipBusy)
                } else {
                    HibiField(hibiText("invitations.code"), "hibi-invite-code", draft, { draft = it }, colors,
                        enabled = !view.membershipBusy,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                        visualTransformation = PasswordVisualTransformation())
                    BodyText(hibiText("invitations.accept_body"), colors)
                }
                if (submitted) {
                    if (view.membershipBusy) HibiStatus(hibiText("spaces.updating_memberships"), colors)
                    else submissionError?.let { HibiStatus(hibiText(it), colors, isError = true) }
                }
            }
            HibiSpaceAction.Invite -> {
                val issued = view.issued
                if (view.spaceBusy) HibiStatus(hibiText(if (submitted) "invitations.creating" else "spaces.updating"), colors)
                else if (submitted) view.spaceMessage?.let { HibiStatus(hibiText(it), colors, isError = true) }
                if (issued == null) {
                    BodyText(hibiText("invitations.create_body"), colors)
                } else {
                    BodyText(hibiText("invitations.share_warning"), colors)
                    BasicText(issued.code, style = hibiTitleStyle(colors).copy(fontSize = 18.sp, lineHeight = 24.sp))
                    HibiButton(hibiText("invitations.hide_code"), colors, variant = HibiButtonVariant.Quiet, onClick = spaces::dismissCode)
                }
            }
            HibiSpaceAction.Invitations -> {
                val target = checkNotNull(id)
                if (!refreshingInvitations) {
                    if (view.spaceBusy) HibiStatus(hibiText("invitations.updating"), colors)
                    else view.spaceMessage?.let {
                        HibiStatus(hibiText(it), colors, isError = true)
                        HibiButton(hibiText("common.retry"), colors, Modifier.testTag("hibi-invitations-retry"),
                            variant = HibiButtonVariant.Quiet, enabled = canUpdateSpace) {
                            reloadInvitations(userInitiated = true)
                        }
                    }
                }
                val invitations = view.invitations
                if (invitations?.isEmpty() == true) BodyText(hibiText("invitations.empty"), colors)
                if (!invitations.isNullOrEmpty()) {
                    val expiryFormat = invitationExpiryFormat()
                    invitations.forEachIndexed { index, invite ->
                        key(invite.id) {
                            BodyText(hibiText("invitations.expiry", "position" to (index + 1),
                                "expiry" to invitationExpiry(expiryFormat, invite.expiresAt)), colors)
                            HibiButton(hibiText("invitations.revoke"), colors, Modifier.testTag("hibi-revoke-${invite.id}"),
                                variant = HibiButtonVariant.Danger, enabled = canUpdateSpace) { spaces.revoke(target, invite.id) }
                        }
                    }
                }
            }
            HibiSpaceAction.Leave -> {
                BodyText(hibiText("spaces.leave_warning"), colors)
                if (submitted) {
                    if (view.membershipBusy) HibiStatus(hibiText("spaces.leaving"), colors)
                    else view.spaceMessage?.let { HibiStatus(hibiText(it), colors, isError = true) }
                }
            }
        }
    }
}

@Composable
private fun invitationExpiryFormat(): DateIntervalFormat {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val language = selectHibiLocale(context)
    val preferences = configuration.locales
    val locale = (0 until preferences.size()).asSequence().map(preferences::get)
        .firstOrNull { it.language == language } ?: Locale.forLanguageTag(language)
    val skeleton = if (DateFormat.is24HourFormat(context)) "yMMMMdHm" else "yMMMMdhm"
    return DateIntervalFormat.getInstance(skeleton, locale)
}

private fun invitationExpiry(format: DateIntervalFormat, expiresAt: String): String {
    val millis = runCatching { Instant.parse(expiresAt).toEpochMilli() }.getOrNull() ?: return expiresAt
    return format.format(DateInterval(millis, millis), StringBuffer(), FieldPosition(0)).toString()
}
