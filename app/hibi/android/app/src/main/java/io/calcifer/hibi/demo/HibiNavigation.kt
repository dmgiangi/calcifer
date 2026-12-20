package io.calcifer.hibi.demo

import android.content.Context

internal data class HibiDestination(val section: HibiSection, val spaceId: String?)

internal interface HibiNavigationStore {
    fun read(accountId: String): HibiDestination?
    fun write(accountId: String, destination: HibiDestination)
    fun clear(accountId: String)
}

internal class LocalHibiNavigationStore(context: Context) : HibiNavigationStore {
    private val preferences = context.getSharedPreferences("hibi_navigation", Context.MODE_PRIVATE)

    override fun read(accountId: String): HibiDestination? {
        val key = preferences.getString("$accountId.section", null) ?: return null
        val section = HibiSection.entries.firstOrNull { it.key == key }
            ?: HibiSection.SHOPPING
        return HibiDestination(section, preferences.getString("$accountId.space", null))
    }

    override fun write(accountId: String, destination: HibiDestination) {
        preferences.edit()
            .putString("$accountId.section", destination.section.key)
            .putString("$accountId.space", destination.spaceId)
            .apply()
    }

    override fun clear(accountId: String) {
        preferences.edit().remove("$accountId.section").remove("$accountId.space").apply()
    }
}
