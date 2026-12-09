package io.calcifer.hibi.demo

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext

internal data class HibiMessage(val key: String, val arguments: Map<String, Any> = emptyMap())

internal val LocalHibiCatalog = staticCompositionLocalOf<(() -> HibiCatalogSnapshot)?> { null }

@Composable
internal fun hibiText(key: String, vararg arguments: Pair<String, Any>): String =
    hibiText(HibiMessage(key, arguments.toMap()))

@Composable
internal fun hibiText(message: HibiMessage): String {
    val snapshot = LocalHibiCatalog.current?.invoke() ?: run {
        // Previews and direct HibiScreen callers use only the APK snapshot, never the updater.
        val context = LocalContext.current
        val configuration = LocalConfiguration.current
        remember(context, configuration) { HibiBundledCatalogs.get(context, selectHibiLocale(context)) }
    }
    return remember(snapshot, message) { snapshot.format(message) }
}
