package io.calcifer.hibi.demo

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.UUID

internal class HibiApiRequest private constructor(
    val method: String,
    val path: String,
    val success: Int = 200,
    val body: JSONObject? = null,
) {
    val failureMessage get() = if (method == "GET") "Could not load spaces or invitations. Try again."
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
        private fun spacePath(id: String) = "$SPACES/${uuid(id)}"
        private fun invitesPath(id: String) = "${spacePath(id)}/invitations"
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
    OTHER(null),
}

internal fun hibiApiError(status: Int, error: String?) = when (status to error) {
    409 to "space_name_conflict" -> HibiApiError.NAME_CONFLICT
    400 to "invalid_space_name" -> HibiApiError.INVALID_NAME
    409 to "already_member" -> HibiApiError.ALREADY_MEMBER
    404 to "invitation_unavailable" -> HibiApiError.INVITATION_UNAVAILABLE
    404 to "space_not_found" -> HibiApiError.SPACE_NOT_FOUND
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

    fun label(space: HibiSpace): String = if (memberships.orEmpty().any {
        it.id != space.id && it.name.trim().equals(space.name.trim(), ignoreCase = true)
    }) "${space.name} (${space.id})" else space.name
}

/** Main-dispatcher state shared by all screens in a single authenticated session. */
internal class HibiSpaces(main: CoroutineDispatcher, private val request: suspend (HibiApiRequest) -> JSONObject) {
    var view by mutableStateOf(HibiSpacesView())
        private set
    private val scope = CoroutineScope(SupervisorJob() + main)
    private var closed = false
    private var selection = 0L
    private var codeVisibility = 0L
    private var membershipRevision = 0L

    fun close() {
        closed = true
        view = HibiSpacesView()
        scope.cancel()
    }

    fun refreshMemberships() {
        val revision = membershipRevision
        changeMembership(HibiApiRequest.spaces()) { response ->
            val all = response.list("spaces", ::readSpace)
            // A space-specific 404 may have invalidated a membership while this list was in flight.
            if (revision == membershipRevision) replaceMemberships(all)
            view.activeId?.let(::refreshInvitations)
        }
    }

    fun create(name: String) = addMembership(HibiApiRequest.create(name))
    fun accept(code: String) = addMembership(HibiApiRequest.accept(code.trim()))

    private fun addMembership(call: HibiApiRequest) = changeMembership(call) { response ->
        val space = readSpace(response)
        replaceMemberships(view.memberships.orEmpty().filterNot { it.id == space.id } + space)
    }

    fun leave(id: String) {
        if (view.activeId != id) return
        changeMembership(HibiApiRequest.leave(id), leaving = id) { forgetMembership(id) }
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
        if (!closed && view.activeId == id && view.issued === issued) share(issued.code)
    }

    fun refreshInvitations(id: String) = forSpace(id, "Could not load the space or its invitations. Try again.") { current ->
        val space = readSpace(request(HibiApiRequest.space(id)))
        if (!current()) return@forSpace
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

    fun issue(id: String) = forSpace(id, "Could not confirm invitation creation. Refresh invitations before trying again.") { current ->
        dismissCode()
        val visible = codeVisibility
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

    fun revoke(id: String, invite: String) = forSpace(id, "Could not confirm revocation. Refresh invitations before trying again.") { current ->
        request(HibiApiRequest.revoke(id, invite))
        if (current()) view = view.copy(
            invitations = view.invitations.orEmpty().filterNot { it.id == invite },
            issued = view.issued?.takeUnless { it.invitation.id == invite },
        )
    }

    private fun changeMembership(
        call: HibiApiRequest,
        leaving: String? = null,
        apply: (JSONObject) -> Unit,
    ) {
        if (closed || view.membershipBusy) return
        val selected = selection
        view = view.copy(membershipBusy = true, membershipMessage = null)
        scope.launch {
            try {
                if (view.accountId == null) {
                    val account = request(HibiApiRequest.account()).id("account_id")
                    if (closed) return@launch
                    view = view.copy(accountId = account)
                }
                val response = request(call)
                if (!closed) apply(response)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (!closed) {
                    val failure = message(e, call.failureMessage)
                    if (leaving == null) view = view.copy(membershipMessage = failure)
                    else if (e is HibiApiFailure && e.error == HibiApiError.SPACE_NOT_FOUND) {
                        val wasSelected = selected == selection
                        forgetMembership(leaving)
                        if (wasSelected) view = view.copy(membershipMessage = failure)
                    } else if (selected == selection) view = view.copy(spaceMessage = failure)
                }
            } finally {
                if (!closed) view = view.copy(membershipBusy = false)
            }
        }
    }

    private fun forSpace(id: String, fallback: String, action: suspend (current: () -> Boolean) -> Unit) {
        if (closed || view.activeId != id || view.spaceBusy) return
        val selected = selection
        val current = { !closed && selection == selected }
        view = view.copy(spaceBusy = true, spaceMessage = null)
        scope.launch {
            try {
                if (current()) action(current)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (current()) {
                    if (e is HibiApiFailure && e.error == HibiApiError.SPACE_NOT_FOUND) {
                        forgetMembership(id)
                        view = view.copy(membershipMessage = e.error.message)
                    } else view = view.copy(spaceMessage = message(e, fallback))
                }
            } finally {
                if (current()) view = view.copy(spaceBusy = false)
            }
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
