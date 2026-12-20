package io.calcifer.hibi.demo

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import kotlinx.coroutines.CancellationException

@Composable
internal fun HibiScreen(
    session: HibiAuth = HibiSession,
    shareInvite: ((String) -> Unit)? = null,
    navigation: HibiNavigationStore? = null,
    themePreference: HibiThemePreference? = null,
    openBrowser: (Uri) -> Unit,
) {
    val context = LocalContext.current
    val preference = themePreference ?: remember(context) { HibiThemePreference(context) }
    val appearance by preference.observe()
    val dark = appearance.mode.isDark(isSystemInDarkTheme())
    val decor = LocalView.current
    SideEffect {
        (decor.context as? Activity)?.window?.let { window ->
            val bars = WindowCompat.getInsetsController(window, decor)
            bars.isAppearanceLightStatusBars = !dark
            bars.isAppearanceLightNavigationBars = !dark
        }
    }
    CompositionLocalProvider(LocalHibiColors provides appearance.theme.colors(dark)) {
        HibiScreenContent(session, shareInvite, navigation, appearance, preference, openBrowser)
    }
}

@Composable
private fun HibiScreenContent(
    session: HibiAuth, shareInvite: ((String) -> Unit)?, navigation: HibiNavigationStore?,
    appearance: HibiAppearance, preference: HibiThemePreference, openBrowser: (Uri) -> Unit,
) {
    val view = session.view
    val spaces = session.spaces
    val context = LocalContext.current
    val navStore = navigation ?: remember(context) { LocalHibiNavigationStore(context) }
    if (view.signedIn && spaces != null) {
        val chooserTitle = hibiText("invitations.share_title")
        HibiWorkspace(session, spaces, navStore, appearance, preference, shareInvite ?: { code ->
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, code)
            context.startActivity(Intent.createChooser(send, chooserTitle))
        })
        return
    }
    val colors = hibiColors()
    val activity = LocalActivity.current
    var privacyUnavailable by remember { mutableStateOf(false) }
    SignInPanel(colors) {
        when {
            view.pending -> {
                HibiStatus(hibiText("auth.browser_pending"), colors)
                HibiButton(hibiText("auth.cancel_sign_in"), colors, onClick = session::cancelBrowser)
            }
            view.restoring -> {
                HibiStatus(hibiText("auth.restoring"), colors)
                HibiButton(hibiText("auth.sign_out"), colors, onClick = session::signOut)
            }
            view.clearing -> HibiStatus(hibiText("auth.clearing"), colors)
            view.busy -> HibiStatus(hibiText("auth.signing_in"), colors)
            else -> {
                BodyText(hibiText("auth.tagline"), colors, align = TextAlign.Center)
                HibiButton(hibiSignInLabel(), colors, Modifier.fillMaxWidth(), variant = HibiButtonVariant.Primary) {
                    startHibiSignIn(session, activity, openBrowser)
                }
                hibiSignInHint?.let { HibiStatus(hibiText(it), colors) }
            }
        }
        view.message?.let {
            HibiStatus(hibiAuthMessage(it), colors, isError = it.key != "account_deletion.completed")
        }
        hibiPrivacyNotice()?.let { (label, url) ->
            HibiButton(label, colors, variant = HibiButtonVariant.Quiet) {
                privacyUnavailable = try {
                    openBrowser(url)
                    false
                } catch (_: android.content.ActivityNotFoundException) {
                    true
                }
            }
        }
        if (privacyUnavailable) HibiStatus(hibiText("auth.error.no_browser"), colors, isError = true)
    }
}

@Composable
private fun HibiWorkspace(
    session: HibiAuth, spaces: HibiSpaces, navigation: HibiNavigationStore,
    appearance: HibiAppearance, preference: HibiThemePreference, share: (String) -> Unit,
) {
    val view = spaces.view
    val accountId = view.accountId
    var dialog by remember(session, spaces) { mutableStateOf<HibiSpaceDialog?>(null) }
    var showThemePicker by remember(session, spaces) { mutableStateOf(false) }
    var showLanguagePicker by remember(session, spaces) { mutableStateOf(false) }
    var showDeletion by remember(session, spaces) { mutableStateOf(false) }
    var section by remember(spaces) { mutableStateOf(HibiSection.SHOPPING) }
    var initialized by remember(spaces) { mutableStateOf(false) }
    LaunchedEffect(spaces) {
        if (spaces.view.memberships == null) spaces.refreshMemberships()
    }
    LaunchedEffect(spaces, accountId, view.memberships) {
        if (!initialized && accountId != null && view.memberships != null) {
            val saved = navigation.read(accountId)
            section = saved?.section ?: HibiSection.SHOPPING
            spaces.restoreSelection(saved?.spaceId)
            initialized = true
        }
    }
    LaunchedEffect(spaces, accountId, initialized, section, view.activeId) {
        if (initialized && accountId != null) navigation.write(accountId, HibiDestination(section, view.activeId))
    }

    fun openDialog(action: HibiSpaceAction) {
        if (dialog != null || session.spaces !== spaces) return
        val current = spaces.view
        val target = if (action.scoped) current.activeSpace ?: return else null
        if (!action.scoped && current.membershipBusy) return
        if (action == HibiSpaceAction.Invite) spaces.dismissCode()
        dialog = HibiSpaceDialog(action, target?.id, target?.let(current::label))
    }

    // Dialogs are siblings, so opening one doesn't reset section scroll or the Shopping accordion.
    val spaceId = view.activeSpace?.id
    key(session, spaces, accountId, spaceId, section) {
        val shopping = if (section == HibiSection.SHOPPING && initialized && accountId != null && spaceId != null) {
            remember {
                fun isCurrent() = session.spaces === spaces && spaces.view.activeSpace?.id == spaceId
                HibiShopping(spaceId) { call ->
                    if (!isCurrent()) throw CancellationException()
                    try {
                        session.requestApi(call).also {
                            if (!isCurrent()) throw CancellationException()
                        }
                    } catch (failure: HibiApiFailure) {
                        if (!isCurrent()) throw CancellationException()
                        // Listing has no cart or item target: a 404 means the space is no longer accessible.
                        if (failure.error == HibiApiError.SPACE_NOT_FOUND ||
                            (call.method == "GET" && failure.error == HibiApiError.SHOPPING_NOT_FOUND)
                        ) {
                            spaces.select(null)
                            spaces.refreshMemberships()
                        }
                        throw failure
                    }
                }
            }
        } else null
        HibiSectionScreen(
            view = view,
            section = section,
            shopping = shopping,
            onSection = { section = it },
            onSpace = spaces::select,
            onSpaceAction = ::openDialog,
            reloadMemberships = {
                spaces.reloadMemberships() && (spaceId == null || spaces.view.activeSpace?.id == spaceId)
            },
            refreshBlocked = dialog != null || showThemePicker || showLanguagePicker || showDeletion,
            onTheme = { showThemePicker = true },
            onLanguage = { showLanguagePicker = true },
            onSignOut = session::signOut,
            onDeleteAccount = if (session.canDeleteAccount) ({ showDeletion = true }) else null,
        )
    }
    if (showDeletion) HibiAccountDeletionDialog(session, navigation) { showDeletion = false }
    if (showThemePicker) HibiThemeDialog(appearance, preference::select, preference::selectMode) { showThemePicker = false }
    if (showLanguagePicker) HibiLanguageDialog { showLanguagePicker = false }
    dialog?.let { opened ->
        fun closeDialog() {
            if (dialog !== opened) return
            if (opened.action == HibiSpaceAction.Invite) spaces.dismissCode()
            dialog = null
        }
        key(opened) {
            HibiSpaceActionDialog(opened, spaces, share, onDismiss = ::closeDialog, onAdded = { id ->
                if (dialog === opened && session.spaces === spaces) {
                    spaces.select(id)
                    closeDialog()
                }
            })
        }
    }
}

@Composable
private fun HibiAccountDeletionDialog(session: HibiAuth, navigation: HibiNavigationStore, onDismiss: () -> Unit) {
    val colors = hibiColors()
    val state = session.view.deletion
    val pending = state == HibiDeletionState.Pending
    val unknown = state == HibiDeletionState.Unknown
    HibiDialog(
        title = hibiText("account_deletion.title"), colors = colors, onDismiss = onDismiss,
        dismissLabel = hibiText(if (unknown) "common.close" else "common.cancel"), dismissEnabled = !pending,
        primaryAction = if (unknown) null else HibiDialogAction(
            hibiText("account_deletion.action"), "hibi-confirm-delete-account", enabled = !pending,
            variant = HibiButtonVariant.DangerPrimary,
        ) { session.deleteAccount(navigation::clear) },
    ) {
        if (!unknown) HibiStatus(hibiText("account_deletion.description"), colors, announce = false)
        when (state) {
            HibiDeletionState.Pending -> HibiStatus(hibiText("account_deletion.pending"), colors)
            HibiDeletionState.NotSent -> HibiStatus(hibiText("account_deletion.not_sent"), colors, isError = true)
            HibiDeletionState.Unknown -> HibiStatus(hibiText("account_deletion.unknown"), colors, isError = true)
            null -> Unit
        }
    }
}

@Composable
private fun SignInPanel(colors: ShellColors, content: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize().background(colors.canvas).safeDrawingPadding(), contentAlignment = Alignment.Center) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp).widthIn(max = 320.dp).fillMaxWidth()
                .verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp), horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            BasicText("Hibi", Modifier.semantics { heading() }, hibiTitleStyle(colors, TextAlign.Center, wordmark = true))
            HibiAccentRule(colors, Modifier.width(48.dp))
            content()
        }
    }
}
