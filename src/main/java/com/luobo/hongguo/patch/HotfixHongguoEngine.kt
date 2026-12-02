package com.luobo.hongguo.patch

import com.luobo.hongguo.bridge.BaseHongguoPlaybackPlugin
import com.luobo.hongguo.bridge.HongguoBridgeContract
import com.luobo.hongguo.bridge.HongguoBridgeVideoModel
import com.luobo.hongguo.bridge.HongguoHttpRequest
import org.json.JSONObject

/**
 * Remote hot-loadable Hongguo playback plugin entry.
 *
 * When Hongguo upstream changes playback endpoints, headers, or signing rules,
 * update this file (or additional helper files under com.luobo.hongguo.patch.*)
 * and set "dexEnabled": true + bump "patchVersion" in hotfix-config.json.
 */
class HotfixHongguoEngine : BaseHongguoPlaybackPlugin() {

    override val pluginId: String = "hongguo_remote_patch"
    override val pluginVersion: String = "1.0.0"

    override fun onInitialized() {
        host.log(
            HongguoBridgeContract.LOG_INFO,
            "Patch",
            "HotfixHongguoEngine initialized (ver=$pluginVersion)"
        )
    }

    override fun resolveVideoModels(
        primaryVid: String,
        upcomingVids: List<String>,
        cancelToken: Any?
    ): Map<String, HongguoBridgeVideoModel> {
        // Implement updated signature / API request logic here using host.executeHttp(...)
        // and return Map<vid, HongguoBridgeVideoModel>. Returning emptyMap() falls through cleanly.
        if (host.isCancelled(cancelToken)) return emptyMap()
        val sampleConfig = currentConfig
        if (sampleConfig.customFlags["probeHealthUrl"] != null) {
            val probeUrl = sampleConfig.customFlags["probeHealthUrl"].orEmpty()
            if (probeUrl.startsWith("https://")) {
                val resp = host.executeHttp(HongguoHttpRequest(url = probeUrl), cancelToken)
                if (resp.isSuccessful) {
                    runCatching { JSONObject(resp.bodyStringUtf8()) }
                }
            }
        }
        return emptyMap()
    }
}
