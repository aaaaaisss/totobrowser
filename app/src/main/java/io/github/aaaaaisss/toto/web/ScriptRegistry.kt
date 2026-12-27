package io.github.aaaaaisss.toto.web

import android.content.Context
import io.github.aaaaaisss.toto.core.adblock.AdLayers
import org.json.JSONObject

/**
 * 注入スクリプトの資産管理（docs/DESIGN.md 原則4）。
 * スクリプト本体は assets/scripts/ に置き、ここはメタデータ
 * （対象オリジン・属する層）と合成だけを持つ。文字列埋め込みはしない。
 */
object ScriptRegistry {

    /** document-start script の対象オリジン。YouTube系のみ。 */
    val YOUTUBE_ORIGINS: Set<String> = setOf(
        "https://youtube.com",
        "https://*.youtube.com",
        "https://youtu.be",
    )

    private data class ScriptAsset(val path: String, val enabled: (AdLayers) -> Boolean)

    private val ASSETS = listOf(
        ScriptAsset("scripts/sw-kill.js") { it.serviceWorkerKill },
        ScriptAsset("scripts/youtube-prune.js") { it.prune },
        ScriptAsset("scripts/youtube-skip.js") { it.skipAssist },
    )

    private var cache: Map<String, String> = emptyMap()

    /**
     * 有効な層のスクリプトを1本に合成する。全層OFFなら null。
     * cosmetic CSS は style 要素注入のJSへ包む。
     */
    fun compose(context: Context, layers: AdLayers): String? {
        val parts = mutableListOf<String>()
        if (layers.cosmeticCss) {
            val css = readAsset(context, "scripts/youtube-cosmetic.css")
            parts += "(function(){var s=document.createElement('style');" +
                "s.textContent=" + JSONObject.quote(css) + ";" +
                "(document.head||document.documentElement).appendChild(s);})();"
        }
        for (asset in ASSETS) {
            if (asset.enabled(layers)) parts += readAsset(context, asset.path)
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString("\n")
    }

    private fun readAsset(context: Context, path: String): String {
        cache[path]?.let { return it }
        val text = context.assets.open(path).bufferedReader().use { it.readText() }
        cache = cache + (path to text)
        return text
    }
}
