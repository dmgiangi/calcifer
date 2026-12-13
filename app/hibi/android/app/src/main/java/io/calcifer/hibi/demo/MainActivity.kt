package io.calcifer.hibi.demo

import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.sp

class MainActivity : ComponentActivity() {
    private lateinit var catalogs: HibiCatalogUpdates
    private var catalogForeground = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        catalogs = hibiCatalogUpdates(this)
        selectCatalog()
        if (HibiSession.enabled) {
            val shoppingCatalog = hibiShoppingCatalog(this, useNetwork = true)
            setContent {
                CompositionLocalProvider(LocalHibiCatalog provides { catalogs.snapshot }, LocalHibiShoppingCatalog provides shoppingCatalog) {
                    HibiScreen { url -> startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, url)) }
                }
            }
            return
        }
        setContent {
            Box(
                modifier = Modifier.fillMaxSize().background(Color(0xFFF5F7FA)),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = stringResource(R.string.hello_world),
                    style = TextStyle(color = Color(0xFF18212C), fontSize = 28.sp),
                )
            }
        }
    }

    private var leftForBrowser = false

    override fun onStart() {
        super.onStart()
        catalogForeground = true
        selectCatalog()
        catalogs.revalidate()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (selectCatalog() && catalogForeground) catalogs.revalidate()
    }

    private fun selectCatalog(): Boolean = catalogs.select(selectHibiLocale(this))

    override fun onStop() {
        catalogForeground = false
        super.onStop()
        if (HibiSession.waitingForBrowser) leftForBrowser = true
    }

    override fun onResume() {
        super.onResume()
        if (leftForBrowser) HibiSession.cancelBrowser()
        leftForBrowser = false
        HibiSession.foreground()
    }
}
