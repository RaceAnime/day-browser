package com.daybrowser.app.engine

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import com.daybrowser.app.data.BrowserSettings
import com.daybrowser.app.data.GrabbedMedia
import com.daybrowser.app.data.ProxyType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import org.mozilla.geckoview.ContentBlocking
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebExtensionController
import java.io.File

data class InstalledAddon(
    val id: String,
    val name: String,
    val version: String,
    val description: String,
    val enabled: Boolean,
    val extension: WebExtension
)

/**
 * Clean-room Mozilla GeckoView singleton powering Day Browser:
 * - Real Firefox WebExtensions (.xpi) add-on support
 * - Built-in Day Shield & Media Grabber native messaging bridge
 * - Strict Enhanced Tracking Protection + DoH + HTTP/SOCKS5 Proxy config YAML
 */
object DayGeckoEngine {
    private const val SHIELD_ASSET = "resource://android/assets/extensions/day-shield/"
    const val SHIELD_ID = "day-shield@daybrowser.app"
    private const val NATIVE_APP = "day_shield"

    private val mainHandler = Handler(Looper.getMainLooper())
    private var runtime: GeckoRuntime? = null
    private var shieldPort: WebExtension.Port? = null
    private var currentSettings: BrowserSettings = BrowserSettings()

    private val _mediaList = MutableStateFlow<List<GrabbedMedia>>(emptyList())
    val mediaList: StateFlow<List<GrabbedMedia>> = _mediaList

    private val _blockedSessionCount = MutableStateFlow(0L)
    val blockedSessionCount: StateFlow<Long> = _blockedSessionCount

    private val _addons = MutableStateFlow<List<InstalledAddon>>(emptyList())
    val addons: StateFlow<List<InstalledAddon>> = _addons

    private val _addonMessage = MutableStateFlow<String?>(null)
    val addonMessage: StateFlow<String?> = _addonMessage

    private var onTotalBlockedInc: (() -> Unit)? = null

    fun getOrCreateRuntime(
        context: Context,
        settings: BrowserSettings,
        onBlockedIncrement: () -> Unit
    ): GeckoRuntime {
        currentSettings = settings
        onTotalBlockedInc = onBlockedIncrement
        runtime?.let { return it }

        val configFile = writeGeckoConfig(context.applicationContext, settings)

        val cbSettings = ContentBlocking.Settings.Builder()
            .antiTracking(ContentBlocking.AntiTracking.DEFAULT or ContentBlocking.AntiTracking.STP)
            .safeBrowsing(ContentBlocking.SafeBrowsing.DEFAULT)
            .enhancedTrackingProtectionLevel(
                if (settings.adBlockEnabled) ContentBlocking.EtpLevel.STRICT
                else ContentBlocking.EtpLevel.NONE
            )
            .build()

        val rtSettings = GeckoRuntimeSettings.Builder()
            .configFilePath(configFile.absolutePath)
            .contentBlocking(cbSettings)
            .javaScriptEnabled(true)
            .automaticFontSizeAdjustment(true)
            .preferredColorScheme(
                if (settings.darkMode) GeckoRuntimeSettings.COLOR_SCHEME_DARK
                else GeckoRuntimeSettings.COLOR_SCHEME_LIGHT
            )
            .aboutConfigEnabled(true)
            .build()

        val created = GeckoRuntime.create(context.applicationContext, rtSettings)
        runtime = created
        installDayShield(created)
        refreshAddons()
        return created
    }

    /**
     * Writes GeckoView's official YAML startup config for DoH, HTTP/SOCKS5 proxy,
     * and popup suppression. Network routing changes take effect on next app restart.
     */
    fun writeGeckoConfig(context: Context, settings: BrowserSettings): File {
        val file = File(context.filesDir, "day-gecko-config.yaml")
        val sb = StringBuilder()
        sb.appendLine("prefs:")
        sb.appendLine("  dom.disable_open_during_load: true")
        sb.appendLine("  privacy.trackingprotection.enabled: ${settings.adBlockEnabled}")
        sb.appendLine("  privacy.donottrackheader.enabled: true")
        sb.appendLine("  browser.tabs.warnOnClose: false")
        sb.appendLine("  extensions.webextensions.remote: true")
        sb.appendLine("  network.trr.mode: ${settings.dohProvider.mode}")
        if (settings.dohProvider.uri.isNotBlank()) {
            sb.appendLine("  network.trr.uri: \"${settings.dohProvider.uri}\"")
        }
        if (settings.proxyEnabled && settings.proxyHost.isNotBlank()) {
            sb.appendLine("  network.proxy.type: 1")
            if (settings.proxyType == ProxyType.SOCKS5) {
                sb.appendLine("  network.proxy.socks: \"${settings.proxyHost}\"")
                sb.appendLine("  network.proxy.socks_port: ${settings.proxyPort}")
                sb.appendLine("  network.proxy.socks_version: 5")
                sb.appendLine("  network.proxy.socks_remote_dns: true")
            } else {
                sb.appendLine("  network.proxy.http: \"${settings.proxyHost}\"")
                sb.appendLine("  network.proxy.http_port: ${settings.proxyPort}")
                sb.appendLine("  network.proxy.ssl: \"${settings.proxyHost}\"")
                sb.appendLine("  network.proxy.ssl_port: ${settings.proxyPort}")
            }
        } else {
            sb.appendLine("  network.proxy.type: 0")
        }
        file.writeText(sb.toString(), Charsets.UTF_8)
        return file
    }

    fun applySettingsLive(context: Context, settings: BrowserSettings) {
        currentSettings = settings
        writeGeckoConfig(context.applicationContext, settings)
        runtime?.settings?.let { rs ->
            rs.preferredColorScheme = if (settings.darkMode) {
                GeckoRuntimeSettings.COLOR_SCHEME_DARK
            } else {
                GeckoRuntimeSettings.COLOR_SCHEME_LIGHT
            }
            rs.contentBlocking.setEnhancedTrackingProtectionLevel(
                if (settings.adBlockEnabled) ContentBlocking.EtpLevel.STRICT
                else ContentBlocking.EtpLevel.NONE
            )
        }
        pushShieldConfig()
    }

    fun createSession(isPrivate: Boolean, desktopMode: Boolean): GeckoSession {
        val rt = checkNotNull(runtime) { "GeckoRuntime not initialized" }
        val ss = GeckoSessionSettings.Builder()
            .usePrivateMode(isPrivate)
            .useTrackingProtection(currentSettings.adBlockEnabled)
            .userAgentMode(
                if (desktopMode) GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
                else GeckoSessionSettings.USER_AGENT_MODE_MOBILE
            )
            .build()
        return GeckoSession(ss).apply { open(rt) }
    }

    private fun installDayShield(rt: GeckoRuntime) {
        val messageDelegate = object : WebExtension.MessageDelegate {
            override fun onConnect(port: WebExtension.Port) {
                shieldPort = port
                pushShieldConfig()
                port.setDelegate(object : WebExtension.PortDelegate {
                    override fun onPortMessage(message: Any, port: WebExtension.Port) {
                        val json = when (message) {
                            is JSONObject -> message
                            is Map<*, *> -> runCatching { JSONObject(message) }.getOrNull()
                            else -> null
                        } ?: return

                        when (json.optString("type")) {
                            "blocked" -> {
                                _blockedSessionCount.update { it + 1L }
                                mainHandler.post { onTotalBlockedInc?.invoke() }
                            }
                            "media" -> {
                                val url = json.optString("url")
                                if (url.isNotBlank()) {
                                    val entry = GrabbedMedia(
                                        url = url,
                                        mime = json.optString("mime"),
                                        sizeBytes = json.optLong("size", -1L),
                                        pageUrl = json.optString("page"),
                                        title = json.optString("title")
                                    )
                                    _mediaList.update { old ->
                                        if (old.any { it.url == entry.url }) old
                                        else (listOf(entry) + old).take(120)
                                    }
                                }
                            }
                        }
                    }

                    override fun onDisconnect(port: WebExtension.Port) {
                        if (shieldPort === port) shieldPort = null
                    }
                })
            }
        }

        rt.webExtensionController
            .ensureBuiltIn(SHIELD_ASSET, SHIELD_ID)
            .accept(
                { ext ->
                    if (ext != null) {
                        ext.setMessageDelegate(messageDelegate, NATIVE_APP)
                    }
                },
                { /* Ignore silently on first boot */ }
            )
    }

    private fun pushShieldConfig() {
        val p = shieldPort ?: return
        runCatching {
            val payload = JSONObject()
                .put("type", "config")
                .put("adBlockEnabled", currentSettings.adBlockEnabled)
                .put("mediaGrabberEnabled", currentSettings.mediaGrabberEnabled)
                .put("cookieBlockerEnabled", currentSettings.cookieBlockerEnabled)
            p.postMessage(payload)
        }
    }

    fun clearGrabbedMedia() {
        _mediaList.value = emptyList()
        runCatching {
            shieldPort?.postMessage(JSONObject().put("type", "clear_media"))
        }
    }

    fun refreshAddons() {
        val rt = runtime ?: return
        rt.webExtensionController.list().accept(
            { list ->
                val mapped = (list ?: emptyList())
                    .filter { it.id != SHIELD_ID }
                    .map { ext ->
                        InstalledAddon(
                            id = ext.id,
                            name = ext.metaData.name ?: ext.id,
                            version = ext.metaData.version ?: "",
                            description = ext.metaData.description ?: "",
                            enabled = ext.metaData.enabled,
                            extension = ext
                        )
                    }
                _addons.value = mapped
            },
            { /* ignore */ }
        )
    }

    fun installAddonFromUri(uri: String) {
        val rt = runtime ?: return
        _addonMessage.value = "Installing add-on…"
        rt.webExtensionController.install(uri).accept(
            { ext ->
                _addonMessage.value = "Installed ${ext?.metaData?.name ?: "add-on"}!"
                refreshAddons()
            },
            { err ->
                _addonMessage.value = "Install failed: ${err?.localizedMessage ?: "Unsupported or unsigned .xpi"}"
            }
        )
    }

    fun installAddonFromContentUri(context: Context, uri: Uri) {
        val localFile = runCatching {
            val dir = File(context.cacheDir, "addons").apply { mkdirs() }
            val dst = File(dir, "addon_${System.currentTimeMillis()}.xpi")
            context.contentResolver.openInputStream(uri)?.use { ins ->
                dst.outputStream().use { fos -> ins.copyTo(fos) }
            }
            dst
        }.getOrNull()
        if (localFile == null || !localFile.exists()) {
            _addonMessage.value = "Could not read selected .xpi file"
            return
        }
        installAddonFromUri(Uri.fromFile(localFile).toString())
    }

    fun toggleAddon(addon: InstalledAddon, enabled: Boolean) {
        val rt = runtime ?: return
        val op = if (enabled) {
            rt.webExtensionController.enable(addon.extension, WebExtensionController.EnableSource.USER)
        } else {
            rt.webExtensionController.disable(addon.extension, WebExtensionController.EnableSource.USER)
        }
        op.accept({ refreshAddons() }, { _addonMessage.value = "Could not toggle add-on" })
    }

    fun uninstallAddon(addon: InstalledAddon) {
        val rt = runtime ?: return
        rt.webExtensionController.uninstall(addon.extension).accept(
            {
                _addonMessage.value = "Removed ${addon.name}"
                refreshAddons()
            },
            { _addonMessage.value = "Could not remove add-on" }
        )
    }

    fun clearAddonMessage() {
        _addonMessage.value = null
    }
}
