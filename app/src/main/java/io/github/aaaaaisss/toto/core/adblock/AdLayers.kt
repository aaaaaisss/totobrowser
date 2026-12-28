package io.github.aaaaaisss.toto.core.adblock

/**
 * 広告ブロックの層（docs/DESIGN.md 原則3）。
 * メディア通知・自動再開・速度維持は動画機能であり、ここには含めない。
 */
data class AdLayers(
    val cosmeticCss: Boolean = true,
    val prune: Boolean = true,
    val skipAssist: Boolean = true,
    /** 広告配信ドメインへの通信遮断（ネイティブshouldInterceptRequest）。 */
    val networkBlock: Boolean = true,
    val serviceWorkerKill: Boolean = true,
) {
    companion object {
        val ALL_OFF = AdLayers(
            cosmeticCss = false,
            prune = false,
            skipAssist = false,
            networkBlock = false,
            serviceWorkerKill = false,
        )
    }
}

/** 設定から有効な層を決める純粋関数。トグルOFFで全層が止まることをテストで保証する。 */
fun effectiveLayers(adBlockingEnabled: Boolean, configured: AdLayers): AdLayers =
    if (adBlockingEnabled) configured else AdLayers.ALL_OFF
