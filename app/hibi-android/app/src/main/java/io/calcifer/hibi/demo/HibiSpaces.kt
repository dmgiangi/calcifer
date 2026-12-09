package io.calcifer.hibi.demo

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.UUID

internal class HibiApiRequest private constructor(
    val method: String,
    val path: String,
    val success: Int = 200,
    val body: JSONObject? = null,
    private val loadFailure: String = "Could not load spaces or invitations. Try again.",
) {
    val failureMessage get() = if (method == "GET") loadFailure
        else "Could not confirm the change. Refresh before trying again."

    companion object {
        private const val SPACES = "/api/v1/spaces"
        fun account() = HibiApiRequest("POST", "/api/v1/account")
        fun spaces() = HibiApiRequest("GET", SPACES)
        fun create(name: String) = HibiApiRequest("POST", SPACES, 201, JSONObject().put("name", name))
        fun space(id: String) = HibiApiRequest("GET", spacePath(id))
        fun leave(id: String) = HibiApiRequest("POST", "${spacePath(id)}/leave", 204)
        fun invitations(id: String) = HibiApiRequest("GET", invitesPath(id))
        fun issue(id: String) = HibiApiRequest("POST", invitesPath(id), 201)
        fun revoke(id: String, invite: String) = HibiApiRequest("DELETE", "${invitesPath(id)}/${uuid(invite)}", 204)
        fun accept(code: String) = HibiApiRequest("POST", "/api/v1/invitations/accept", body = JSONObject().put("code", code))
        fun shoppingCarts(id: String) = HibiApiRequest("GET", cartsPath(id), loadFailure = "Could not load shopping carts. Try again.")
        fun createCart(id: String, name: String) = HibiApiRequest("POST", cartsPath(id), 201, JSONObject().put("name", name))
        fun deleteCart(id: String, cart: String) = HibiApiRequest("DELETE", cartPath(id, cart), 204)
        fun addItem(id: String, cart: String, name: String, quantity: String?, note: String?) = HibiApiRequest(
            "POST", "${cartPath(id, cart)}/items", 201, JSONObject().apply {
                put("name", name)
                if (!quantity.isNullOrBlank()) put("quantity", quantity)
                if (!note.isNullOrBlank()) put("note", note)
            },
        )
        fun deleteItem(id: String, cart: String, item: String) = HibiApiRequest("DELETE", "${cartPath(id, cart)}/items/${uuid(item)}", 204)
        private fun spacePath(id: String) = "$SPACES/${uuid(id)}"
        private fun invitesPath(id: String) = "${spacePath(id)}/invitations"
        private fun cartsPath(id: String) = "${spacePath(id)}/shopping/carts"
        private fun cartPath(id: String, cart: String) = "${cartsPath(id)}/${uuid(cart)}"
    }
}

private fun uuid(value: String): String = UUID.fromString(value).toString().also { require(it == value) }
private fun JSONObject.id(field: String = "id") = uuid(getString(field))
private fun <T> JSONObject.list(field: String, read: (JSONObject) -> T): List<T> = getJSONArray(field).let { list ->
    List(list.length()) { read(list.getJSONObject(it)) }
}

internal enum class HibiApiError(val message: String?) {
    NAME_CONFLICT("You already belong to a space with that name."),
    INVALID_NAME("Enter a valid space name."),
    ALREADY_MEMBER("You already belong to this space."),
    INVITATION_UNAVAILABLE("This invitation is unavailable."),
    SPACE_NOT_FOUND("You no longer have access to this space."),
    SHOPPING_NOT_FOUND("This cart or item is no longer available."),
    INVALID_SHOPPING_INPUT("Check the shopping name, quantity, or note and try again."),
    OTHER(null),
}

internal fun hibiApiError(status: Int, error: String?) = when (status to error) {
    409 to "space_name_conflict" -> HibiApiError.NAME_CONFLICT
    400 to "invalid_space_name" -> HibiApiError.INVALID_NAME
    409 to "already_member" -> HibiApiError.ALREADY_MEMBER
    404 to "invitation_unavailable" -> HibiApiError.INVITATION_UNAVAILABLE
    404 to "space_not_found" -> HibiApiError.SPACE_NOT_FOUND
    404 to "shopping_not_found" -> HibiApiError.SHOPPING_NOT_FOUND
    400 to "invalid_shopping_input" -> HibiApiError.INVALID_SHOPPING_INPUT
    else -> HibiApiError.OTHER
}

internal class HibiApiFailure(val error: HibiApiError) : Exception(error.message)

internal data class HibiSpace(val id: String, val name: String)
internal data class HibiInvitation(val id: String, val expiresAt: String)
// Only an issuance response contains a code. Do not include it in a generated toString().
internal class HibiIssuedInvitation(val invitation: HibiInvitation, val code: String)

internal data class HibiSpacesView(
    val accountId: String? = null,
    val memberships: List<HibiSpace>? = null,
    val activeId: String? = null,
    val invitations: List<HibiInvitation>? = null,
    val issued: HibiIssuedInvitation? = null,
    val membershipBusy: Boolean = false,
    val spaceBusy: Boolean = false,
    val membershipMessage: String? = null,
    val spaceMessage: String? = null,
) {
    val activeSpace get() = memberships?.firstOrNull { it.id == activeId }

    fun label(space: HibiSpace): String {
        val matching = memberships.orEmpty().filter { it.name.trim().equals(space.name.trim(), ignoreCase = true) }
        val position = matching.indexOfFirst { it.id == space.id }
        // Put the distinction first so it remains visible when a name is truncated in the wheel.
        return if (matching.size > 1 && position >= 0) "${position + 1} · ${space.name}" else space.name
    }
}

/** Main-dispatcher state shared by all screens in a single authenticated session. */
internal class HibiSpaces(main: CoroutineDispatcher, private val request: suspend (HibiApiRequest) -> JSONObject) {
    var view by mutableStateOf(HibiSpacesView())
        private set
    private val scope = CoroutineScope(SupervisorJob() + main)
    private var closed = false
    private var selection = 0L
    private var consideredInitialSelection = false
    private var codeVisibility = 0L
    private var membershipRevision = 0L

    fun close() {
        closed = true
        view = HibiSpacesView()
        scope.cancel()
    }

    fun refreshMemberships() {
        scope.launch { if (reloadMemberships()) view.activeId?.let(::refreshInvitations) }
    }

    // Foreground reads belong to the invoking surface, not the session's mutation scope.
    suspend fun reloadMemberships(): Boolean {
        val revision = membershipRevision
        val selected = selection
        return runMembershipChange(HibiApiRequest.spaces()) { response ->
            val all = response.list("spaces", ::readSpace)
            // Never reintroduce a space invalidated while this list was in flight.
            if (revision == membershipRevision && selected == selection) replaceMemberships(all)
        }
    }

    fun create(name: String, onAdded: (String) -> Unit = {}, onFailure: ((String) -> Unit)? = null) =
        addMembership(HibiApiRequest.create(name), onAdded, onFailure)

    fun accept(code: String, onAdded: (String) -> Unit = {}, onFailure: ((String) -> Unit)? = null) =
        addMembership(HibiApiRequest.accept(code.trim()), onAdded, onFailure)

    private fun addMembership(call: HibiApiRequest, onAdded: (String) -> Unit, onFailure: ((String) -> Unit)?) =
        changeMembership(call, onFailure = onFailure) { response ->
            val space = readSpace(response)
            replaceMemberships(view.memberships.orEmpty().filterNot { it.id == space.id } + space)
            onAdded(space.id)
        }

    fun leave(id: String, onLeft: () -> Unit = {}) {
        if (view.activeSpace?.id != id || view.spaceBusy) return
        changeMembership(HibiApiRequest.leave(id), leaving = id) {
            forgetMembership(id)
            onLeft()
        }
    }

    fun restoreSelection(preferredId: String?) {
        if (closed || consideredInitialSelection) return
        val memberships = view.memberships ?: return
        consideredInitialSelection = true
        if (view.activeId != null) return
        val permitted = preferredId?.takeIf { id -> memberships.any { it.id == id } }
        select(permitted ?: memberships.singleOrNull()?.id)
    }

    fun select(id: String?) {
        if (closed || id == view.activeId || (id != null && view.memberships.orEmpty().none { it.id == id })) return
        updateSelection(id)
        if (id != null) refreshInvitations(id)
    }

    fun dismissCode() {
        ++codeVisibility
        view = view.copy(issued = null)
    }

    fun shareCode(id: String, issued: HibiIssuedInvitation, share: (String) -> Unit) {
        if (!closed && view.activeSpace?.id == id && view.issued === issued) share(issued.code)
    }

    fun refreshInvitations(id: String) {
        scope.launch { reloadInvitations(id) }
    }

    suspend fun reloadInvitations(id: String): Boolean =
        runForSpace(id, "Could not load the space or its invitations. Try again.") { current ->
            val space = readSpace(request(HibiApiRequest.space(id)))
            if (!current()) return@runForSpace
            require(space.id == id)
            val invites = request(HibiApiRequest.invitations(id)).list("invitations", ::readInvite)
            if (current()) {
                view = view.copy(
                    memberships = view.memberships?.map { if (it.id == id) space else it },
                    invitations = invites,
                    issued = view.issued?.takeIf { issued -> invites.any { it.id == issued.invitation.id } },
                )
            }
        }

    fun issue(id: String) {
        if (closed || view.activeSpace?.id != id || view.spaceBusy || view.membershipBusy) return
        dismissCode()
        // Capture this before dispatch: dismissal may happen even before the coroutine starts.
        val visible = codeVisibility
        forSpace(id, "Could not confirm invitation creation. Refresh invitations before trying again.") { current ->
            val data = request(HibiApiRequest.issue(id))
            val invite = readInvite(data)
            val code = data.getString("code").also { require(it.isNotBlank()) }
            if (current()) {
                view = view.copy(
                    invitations = view.invitations.orEmpty().filterNot { it.id == invite.id } + invite,
                    issued = if (visible == codeVisibility) HibiIssuedInvitation(invite, code) else null,
                )
            }
        }
    }

    fun revoke(id: String, invite: String) {
        if (view.membershipBusy) return
        forSpace(id, "Could not confirm revocation. Refresh invitations before trying again.") { current ->
            request(HibiApiRequest.revoke(id, invite))
            if (current()) view = view.copy(
                invitations = view.invitations.orEmpty().filterNot { it.id == invite },
                issued = view.issued?.takeUnless { it.invitation.id == invite },
            )
        }
    }

    private fun changeMembership(
        call: HibiApiRequest,
        leaving: String? = null,
        onFailure: ((String) -> Unit)? = null,
        apply: (JSONObject) -> Unit,
    ) {
        val selected = selection
        scope.launch { runMembershipChange(call, leaving, onFailure, selected, apply) }
    }

    private suspend fun runMembershipChange(
        call: HibiApiRequest,
        leaving: String? = null,
        onFailure: ((String) -> Unit)? = null,
        selected: Long = selection,
        apply: (JSONObject) -> Unit,
    ): Boolean {
        if (closed || view.membershipBusy) return false
        val context = currentCoroutineContext()
        view = view.copy(membershipBusy = true, membershipMessage = null)
        try {
            if (view.accountId == null) {
                val account = request(HibiApiRequest.account()).id("account_id")
                context.ensureActive()
                if (closed) return false
                view = view.copy(accountId = account)
            }
            if (leaving != null && (selected != selection || view.activeSpace?.id != leaving)) return false
            val response = request(call)
            context.ensureActive()
            if (closed || (call.method == "GET" && selected != selection)) return false
            apply(response)
            return !closed
        } catch (e: Exception) {
            context.ensureActive()
            if (e is CancellationException) throw e
            if (!closed) {
                val failure = message(e, call.failureMessage)
                if (leaving == null) {
                    if (onFailure != null) onFailure(failure)
                    else if (selected == selection) view = view.copy(membershipMessage = failure)
                } else if (e is HibiApiFailure && e.error == HibiApiError.SPACE_NOT_FOUND) {
                    val wasSelected = selected == selection
                    forgetMembership(leaving)
                    if (wasSelected) view = view.copy(membershipMessage = failure)
                } else if (selected == selection) view = view.copy(spaceMessage = failure)
            }
            return false
        } finally {
            if (!closed) view = view.copy(membershipBusy = false)
        }
    }

    private fun forSpace(id: String, fallback: String, action: suspend (current: () -> Boolean) -> Unit) {
        val selected = selection
        scope.launch {
            if (selected == selection) runForSpace(id, fallback, action)
        }
    }

    private suspend fun runForSpace(id: String, fallback: String, action: suspend (current: () -> Boolean) -> Unit): Boolean {
        if (closed || view.activeSpace?.id != id || view.spaceBusy) return false
        val selected = selection
        val context = currentCoroutineContext()
        val sameSpace = { !closed && selection == selected && view.activeSpace?.id == id }
        val current = { context.isActive && sameSpace() }
        view = view.copy(spaceBusy = true, spaceMessage = null)
        try {
            if (current()) action(current)
            context.ensureActive()
            return sameSpace()
        } catch (e: Exception) {
            context.ensureActive()
            if (e is CancellationException) throw e
            if (current()) {
                if (e is HibiApiFailure && e.error == HibiApiError.SPACE_NOT_FOUND) {
                    forgetMembership(id)
                    view = view.copy(membershipMessage = e.error.message)
                } else view = view.copy(spaceMessage = message(e, fallback))
            }
            return false
        } finally {
            if (sameSpace()) view = view.copy(spaceBusy = false)
        }
    }

    private fun replaceMemberships(all: List<HibiSpace>) {
        if (view.activeId != null && all.none { it.id == view.activeId }) updateSelection(null)
        view = view.copy(memberships = all.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER, HibiSpace::name).thenBy { it.id }))
    }

    private fun forgetMembership(id: String) {
        ++membershipRevision
        replaceMemberships(view.memberships.orEmpty().filterNot { it.id == id })
    }

    private fun updateSelection(id: String?) {
        ++selection
        view = view.copy(activeId = id, invitations = null, issued = null, spaceBusy = false, spaceMessage = null)
    }

    private fun message(error: Exception, fallback: String): String = when (error) {
        is HibiApiFailure, is HibiSessionFailure -> error.message ?: fallback
        else -> fallback
    }

    private fun readSpace(data: JSONObject) = HibiSpace(data.id(), data.getString("name"))
    private fun readInvite(data: JSONObject) = HibiInvitation(data.id(), data.getString("expires_at"))
}
