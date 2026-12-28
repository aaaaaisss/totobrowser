package io.github.aaaaaisss.toto.web

import android.webkit.WebView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

object AdBlockInjector {

    private const val GENERIC_HIDE_CSS = """
        ytd-ad-slot-renderer, ytd-promoted-video-renderer, ytd-promoted-sparkles-web-renderer,
        ytd-display-ad-renderer, ytd-action-companion-ad-renderer, ytd-companion-slot-renderer,
        ytd-in-feed-ad-layout-renderer, ad-slot-renderer, ytm-companion-ad-renderer,
        ytm-promoted-sparkles-text-search-renderer, ytm-promoted-sparkles-web-renderer, ytm-promoted-video-renderer,
        .ytp-ad-module, .video-ads, #player-ads, .ytp-ad-overlay-container,
        ytd-rich-item-renderer:has(> ytd-ad-slot-renderer),
        ytd-shorts:has(> .ytd-reel-video-renderer > ytd-ad-slot-renderer),
        .ytp-ad-text-overlay, .ytp-ad-preview-container, .ytp-ad-image-overlay,
        [data-ad], [aria-label="広告"], .adsbygoogle, .taboola-container, .outbrain-widget {
            display: none !important;
            visibility: hidden !important;
            height: 0 !important;
            width: 0 !important;
            opacity: 0 !important;
            pointer-events: none !important;
        }

        /* 貫通した広告は末尾へ送るまでの一瞬も見せない */
        .html5-video-player.ad-showing video, .html5-video-player.ad-interrupting video {
            opacity: 0 !important;
        }
    """

    /**
     * 広告ブロックの層。実験で1層ずつON/OFFして因果を分離するための単位。
     * メディア通知・自動再開・再生速度・可視性偽装は動画機能側なので常時有効で、ここには含めない。
     */
    data class Layers(
        val cosmeticCss: Boolean = true,
        /** player/next/reel応答のprune + fetch/XHRフック。フックはpruneに依存するため同一層。 */
        val prune: Boolean = true,
        /** player要求のclientScreenをADUNITへ書き換える。prune最小化と因果を分けるため別フラグ。 */
        val adunitRewrite: Boolean = true,
        /** playabilityStatus配下のerrorScreen/reason削除（黒画面対策）。キー削減とは別実験にするため別フラグ。 */
        val playabilityCleanup: Boolean = true,
        /** 貫通広告のスキップ/末尾シーク補助。 */
        val skipAssist: Boolean = true,
        /** Service Workerとキャッシュの削除。 */
        val serviceWorkerKill: Boolean = true,
        /** 広告配信ドメインへの通信遮断。実体はネイティブ側shouldInterceptRequestで、
            ここでは層の定義とトグル連動だけを持つ。 */
        val networkBlock: Boolean = true,
    ) {
        companion object {
            val ALL_OFF = Layers(cosmeticCss = false, prune = false, adunitRewrite = false, playabilityCleanup = false, skipAssist = false, serviceWorkerKill = false, networkBlock = false)
        }
    }

    /**
     * 測定カウンタの入口。層のON/OFFに関わらず置き、ALL_OFF時の貫通数もベースラインとして数える。
     * 読み出しは evaluateJavascript で window.__totoAdStats を見る（新規ブリッジ露出なし）。
     */
    private const val STATS_JS = """
        window.__totoAdStats = window.__totoAdStats || {
            pruneKeyHits: {}, pruneResponses: {}, adunitRewrites: 0,
            adDetected: 0, skipClicks: 0, seekAssists: 0, firstAdDetectedMs: 0, fetchCleanResponses: 0
        };
        function totoStatPrune(source) {
            try {
                const st = window.__totoAdStats;
                st.pruneResponses[source] = (st.pruneResponses[source] || 0) + 1;
            } catch (e) {}
        }
    """

    private const val VISIBILITY_JS = """
        // Page Visibility API の完全偽装
        Object.defineProperty(document, 'hidden', { get: () => false, configurable: true });
        Object.defineProperty(document, 'visibilityState', { get: () => 'visible', configurable: true });
        Object.defineProperty(document, 'webkitHidden', { get: () => false, configurable: true });
        Object.defineProperty(document, 'webkitVisibilityState', { get: () => 'visible', configurable: true });

        // バックグラウンド・PiP中にYouTubeが自分で一時停止しないよう、可視性イベントだけを握りつぶす。
        ['visibilitychange', 'webkitvisibilitychange'].forEach(event => {
            window.addEventListener(event, e => { e.stopImmediatePropagation(); }, true);
            document.addEventListener(event, e => { e.stopImmediatePropagation(); }, true);
        });
        window.addEventListener('blur', e => { e.stopImmediatePropagation(); }, true);
        // pagehide/freezeもページへ渡さない（離脱・PiP遷移でプレーヤーが止まる経路を断つ）。
        // Android側への一時停止通知だけはここで先に行い、メディア状態を古くしない。
        window.addEventListener('pagehide', e => {
            try { if (window.TotoMediaBridge) window.TotoMediaBridge.onMediaPause(); } catch (_) {}
            e.stopImmediatePropagation();
        }, true);
        document.addEventListener('freeze', e => { e.stopImmediatePropagation(); }, true);
        try { Document.prototype.hasFocus = function() { return true; }; } catch (e) {}

        // window.onblur も無効化
        window.onblur = null;
    """


    /**
     * PiP中の寸法偽装。モバイル版プレーヤーはウィンドウが小さいことを検知して
     * 再生を止めるため、PiP中はページへ「実PiP窓と同じ縦横比で、幅は端末の
     * 通常モバイル幅まで拡大した寸法」を見せる。
     * PiP前の画面寸法をそのまま見せると、横動画で縦長レイアウトのまま窓に入り切り取られる。
     * 逆に幅を854pxまで拡大するとモバイルUAと矛盾し、YouTubeがデスクトップ版
     * レイアウトを返してロボット確認まで誘発した（2026-12-28実機）。幅は必ず
     * 通常モバイル幅（412px前後）以下に制限し、縦横比だけを窓に合わせる。
     * 隔離CSSの100vw/100vhは実viewport基準のままなので表示はPiP窓に収まる。
     * ネイティブ側 prepareInlinePipContent / restoreInlinePipContent から
     * __totoSetPipViewportSpoof(true/false) で切り替える。冪等。
     * 解除通知を取りこぼしても、実寸法が平常時へ戻ったresizeで自己解除する。
     */
    private const val PIP_VIEWPORT_JS = """
        (function() {
            if (window.__totoPipViewportInstalled) return;
            window.__totoPipViewportInstalled = true;
            let spoofActive = false;
            // PiP遷移完了後にprepareが走る経路（自動PiP）では、その時点で既に
            // viewportが縮んでいる。平常時の大きな寸法を覚えておく。
            let fullWidth = window.innerWidth || 0, fullHeight = window.innerHeight || 0;
            function rememberFullSize() {
                const w = realInnerWidth(), h = realInnerHeight();
                if (w * h >= 150000) { fullWidth = w; fullHeight = h; }
            }
            function realDescriptor(obj, prop) {
                let o = obj;
                while (o) {
                    const d = Object.getOwnPropertyDescriptor(o, prop);
                    if (d) return d;
                    o = Object.getPrototypeOf(o);
                }
                return null;
            }
            const innerWidthDesc = realDescriptor(window, 'innerWidth');
            const innerHeightDesc = realDescriptor(window, 'innerHeight');
            function realInnerWidth() {
                try { return innerWidthDesc.get.call(window) || 0; } catch (e) { return 0; }
            }
            function realInnerHeight() {
                try { return innerHeightDesc.get.call(window) || 0; } catch (e) { return 0; }
            }
            // 偽装寸法の幅の上限。平常寸法の短辺（縦持ち412x915なら412、
            // 横持ち915x412でも412）が端末の通常モバイル幅に当たる。
            // 平常寸法をまだ掴めていない（PiP中に文書が始まった等）場合は
            // 一般的なモバイル幅412を上限にする。タブレット等で短辺が大きくても
            // 480で頭打ちにし、デスクトップ判定の幅へは絶対に入れない。
            function mobileWidthCap() {
                if (!(fullWidth > 0 && fullHeight > 0) || fullWidth * fullHeight < 150000) return 412;
                return Math.max(1, Math.min(480, Math.min(fullWidth, fullHeight)));
            }
            // 偽装寸法は「実PiP窓と同じ縦横比で、幅は通常モバイル幅まで拡大した寸法」。
            // 以前はPiP前の画面寸法（縦持ち412x915等）をそのまま見せていたため、
            // 横動画ではプレーヤーが縦長レイアウトで組み立て、横長のPiP窓で
            // 上下/左右が切り取られていた。窓の縦横比に合わせればレイアウトが窓に一致する。
            // 幅を長辺854pxまで拡大した版は、モバイルUAのまま幅だけデスクトップ級になり、
            // YouTubeがデスクトップ版表示とロボット確認を返した。幅は上限内に収める。
            // 横窓480x270なら412x232（通常の視聴ページのプレーヤー幅そのもの）、
            // 縦窓270x480なら412x732で、どちらも「小さい窓で止める」判定は回避できる。
            // 窓がまだ縮んでいない（遷移前・横持ち全画面915x412等）間も上限で切り、
            // 遷移の瞬間にデスクトップ幅を見せない。
            function spoofSize() {
                const cap = mobileWidthCap();
                const rw = realInnerWidth(), rh = realInnerHeight();
                if (rw <= 0 || rh <= 0) {
                    const ratio = (fullWidth > 0 && fullHeight > 0) ? fullHeight / fullWidth : 16 / 9;
                    return { width: cap, height: Math.max(1, Math.round(cap * ratio)) };
                }
                return {
                    width: cap,
                    height: Math.max(1, Math.round(cap * rh / rw))
                };
            }
            // 解除漏れの自己防衛。縮んだ実寸法を一度見た後に平常寸法へ戻ったら、
            // PiPから戻ったのに解除通知を取りこぼしたとみなして自己解除する。
            // 遷移前（まだ縮んでいない）の平常寸法では解除しない。
            let seenShrunk = false;
            function realIsShrunk() {
                const w = realInnerWidth(), h = realInnerHeight();
                return w > 0 && h > 0 && w * h < 150000;
            }
            function realIsFullSize() {
                const w = realInnerWidth(), h = realInnerHeight();
                if (!(w > 0 && h > 0) || w * h < 150000) return false;
                if (!(fullWidth > 0 && fullHeight > 0)) return w >= mobileWidthCap();
                const near = (a, b) => Math.abs(a - b) <= Math.max(8, b * 0.03);
                return (near(w, fullWidth) && near(h, fullHeight)) ||
                    (near(w, fullHeight) && near(h, fullWidth));
            }
            function defineSpoof(obj, prop, spoofValue) {
                if (!obj) return;
                const desc = realDescriptor(obj, prop);
                if (!desc || typeof desc.get !== 'function') return;
                const realGet = desc.get;
                try {
                    Object.defineProperty(obj, prop, {
                        configurable: true,
                        enumerable: desc.enumerable,
                        get: function() {
                            const real = realGet.call(obj);
                            return spoofActive ? spoofValue(real) : real;
                        }
                    });
                } catch (e) {}
            }
            // 幅系はすべて偽装寸法そのものを返す。実寸とのmaxを取ると
            // outerWidth/screen.widthだけ上限を超え、寸法同士の矛盾が
            // デスクトップ判定やロボット確認の材料になる。
            defineSpoof(window, 'innerWidth', () => spoofSize().width);
            defineSpoof(window, 'innerHeight', () => spoofSize().height);
            defineSpoof(window, 'outerWidth', () => spoofSize().width);
            defineSpoof(window, 'outerHeight', () => spoofSize().height);
            if (window.visualViewport) {
                defineSpoof(window.visualViewport, 'width', () => spoofSize().width);
                defineSpoof(window.visualViewport, 'height', () => spoofSize().height);
            }
            if (window.screen) {
                defineSpoof(window.screen, 'width', () => spoofSize().width);
                defineSpoof(window.screen, 'height', () => spoofSize().height);
                defineSpoof(window.screen, 'availWidth', () => spoofSize().width);
                defineSpoof(window.screen, 'availHeight', () => spoofSize().height);
            }
            if (document.documentElement) {
                defineSpoof(document.documentElement, 'clientWidth', () => spoofSize().width);
                defineSpoof(document.documentElement, 'clientHeight', () => spoofSize().height);
            }
            // matchMediaの幅・高さ・向き判定も偽装寸法で評価する。
            const origMatchMedia = window.matchMedia;
            if (typeof origMatchMedia === 'function') {
                window.matchMedia = function(query) {
                    const mql = origMatchMedia.call(window, query);
                    if (!spoofActive || typeof query !== 'string') return mql;
                    const q = query.toLowerCase();
                    if (!/(width|height|orientation)/.test(q)) return mql;
                    const size = spoofSize();
                    let result = true, recognized = false;
                    const re = /\(\s*(min-|max-)?(width|height)\s*:\s*([0-9.]+)px\s*\)/g;
                    let m;
                    while ((m = re.exec(q)) !== null) {
                        recognized = true;
                        const actual = m[2] === 'width' ? size.width : size.height;
                        const value = parseFloat(m[3]);
                        if (m[1] === 'min-' && !(actual >= value)) result = false;
                        else if (m[1] === 'max-' && !(actual <= value)) result = false;
                        else if (!m[1] && actual !== value) result = false;
                    }
                    if (/orientation\s*:\s*portrait/.test(q)) { recognized = true; if (!(size.height >= size.width)) result = false; }
                    if (/orientation\s*:\s*landscape/.test(q)) { recognized = true; if (!(size.width > size.height)) result = false; }
                    if (!recognized) return mql;
                    try { Object.defineProperty(mql, 'matches', { configurable: true, get: () => result }); } catch (e) {}
                    return mql;
                };
            }
            // PiP遷移のresizeは原則ページへ渡さない（小さい実寸法を見て止まる経路を断つ）。
            // ただし窓の縦横比が変わった場合は、偽装寸法（窓比・拡大済み）で
            // レイアウトし直させるため、こちらから1回だけresizeを流す。
            let allowNextResize = false;
            window.addEventListener('resize', e => {
                if (spoofActive) {
                    if (allowNextResize) { allowNextResize = false; }
                    else if (realIsShrunk()) { seenShrunk = true; e.stopImmediatePropagation(); }
                    else if (seenShrunk && realIsFullSize()) {
                        // PiPから戻ったのに解除を取りこぼした。自己解除して
                        // このresizeは実寸法のままページへ通す（PiP外で偽装を残さない）。
                        spoofActive = false;
                        seenShrunk = false;
                        rememberFullSize();
                    }
                    else e.stopImmediatePropagation();
                } else rememberFullSize();
            }, true);
            if (window.visualViewport) {
                window.visualViewport.addEventListener('resize', e => {
                    if (spoofActive && !allowNextResize) e.stopImmediatePropagation();
                }, true);
            }
            function dispatchSpoofResize() {
                allowNextResize = true;
                try { window.dispatchEvent(new Event('resize')); } catch (e) {}
                allowNextResize = false;
            }
            window.__totoSetPipViewportSpoof = function(active) {
                if (active) {
                    // PiP中の再assertで窓寸法を平常寸法として覚え直さない。
                    if (!spoofActive) rememberFullSize();
                    if (realIsShrunk()) seenShrunk = true;
                    if (spoofActive) {
                        // prepare時点で有効化済みでも、PiP遷移完了後に再度呼ばれる。
                        // その時点で窓比が確定しているので、偽装寸法で再レイアウトさせる。
                        dispatchSpoofResize();
                        return;
                    }
                    spoofActive = true;
                    dispatchSpoofResize();
                } else {
                    seenShrunk = false;
                    if (!spoofActive) return;
                    spoofActive = false;
                    // 実寸法へ戻ったことをページへ知らせ、レイアウトを再確定させる。
                    try { window.dispatchEvent(new Event('resize')); } catch (e) {}
                }
            };
        })();
    """

    private const val SW_KILL_JS = """
        // [1] Service Worker とキャッシュの抹殺 (SSAIのキャッシュ再利用を防ぐ)
        if (navigator.serviceWorker) {
            navigator.serviceWorker.getRegistrations().then(regs => regs.forEach(r => r.unregister()));
            if (window.caches) caches.keys().then(keys => keys.forEach(k => caches.delete(k)));
        }
    """

    private const val PRUNE_JS = """
        // [2] JSON改変 (黒画面対策)
        // ★中庸版の思想: status には触れず、errorScreen と reason だけを削除する
        // prune最小化: 広告編成の3キーだけを消す。汎用名（promoted/clientGpu等）の
        // 巻き添え削除を避け、効果を測定カウンタで経路別に見る。
        const AD_KEYS = new Set(['adPlacements', 'playerAds', 'adSlots']);

        function pruneAds(obj, depth = 0) {
            if (!obj || typeof obj !== 'object' || depth > 12) return;
            for (const key in obj) {
                if (AD_KEYS.has(key)) {
                    try {
                        const st = window.__totoAdStats;
                        if (st) st.pruneKeyHits[key] = (st.pruneKeyHits[key] || 0) + 1;
                    } catch (e) {}
                    if (Array.isArray(obj[key])) obj[key] = [];
                    else delete obj[key];
                }
                // ★重要: status には触れない（映像トラック破棄を防止）
                // errorScreen と reason だけを削除してエラー画面を消す
                else if (__TOTO_PLAYABILITY__ && key === 'playabilityStatus' && obj[key]) {
                    delete obj[key].errorScreen;
                    delete obj[key].reason;
                    delete obj[key].adBlockerDetected;
                }
                else {
                    pruneAds(obj[key], depth + 1);
                }
            }
        }

        // グローバル変数フック。
        // configurable:trueだと、後続scriptの `var ytInitialPlayerResponse = {...}` 宣言時に
        // accessorがdata propertyへ置き換えられ、setterを経由せず初期応答が素通りする
        // （初回再生だけ広告が一瞬流れる原因）。configurable:falseにして宣言でも
        // 置き換えられないようにし、代入は必ずsetterを通す。
        ['ytInitialPlayerResponse', 'ytInitialData'].forEach(name => {
            let val;
            try {
                Object.defineProperty(window, name, {
                    get() { return val; },
                    set(v) { totoStatPrune('initial:' + name); pruneAds(v); val = v; },
                    configurable: false,
                    enumerable: true
                });
            } catch (e) {}
        });

        // 初期応答が文字列JSON経由（ytplayer.config.args.raw_player_response等）で
        // 渡る経路の穴埋め。player応答らしい形のものだけpruneし、通常のJSON.parseは素通しする。
        // 初期応答は {playerResponse: {adPlacements: ...}} のように入れ子で渡ることがある。
        // トップレベルだけ見ると素通りするため、浅い深さまで広告キーの有無を探す。
        function totoHasAdKeys(obj, depth) {
            if (!obj || typeof obj !== 'object' || depth > 4) return false;
            // 配列の中まで辿らない。広告キーはplayer応答のオブジェクト階層にあり、
            // 巨大なrenderer配列を全走査すると読み込みが目に見えて遅くなる。
            if (Array.isArray(obj)) return false;
            for (const key in obj) {
                if (AD_KEYS.has(key)) return true;
                if (totoHasAdKeys(obj[key], depth + 1)) return true;
            }
            return false;
        }
        // 文字列の時点で広告キー名を含まなければ、parse結果を一切走査しない。
        // indexOfはネイティブ実装で速く、通常のJSON.parseをほぼ素通しにできる。
        function totoTextMayHaveAds(text) {
            return typeof text === 'string' &&
                (text.indexOf('adPlacements') >= 0 || text.indexOf('playerAds') >= 0 ||
                 text.indexOf('adSlots') >= 0 || text.indexOf('playabilityStatus') >= 0);
        }
        const totoOrigJsonParse = JSON.parse;
        JSON.parse = function(text, reviver) {
            const result = totoOrigJsonParse.call(this, text, reviver);
            try {
                if (result && typeof result === 'object' && totoTextMayHaveAds(text) &&
                    (totoHasAdKeys(result, 0) ||
                     (result.playabilityStatus && result.videoDetails))) {
                    totoStatPrune('json-parse');
                    pruneAds(result);
                }
            } catch (e) {}
            return result;
        };
        // fetchフックを迂回した応答（Service Worker経由等）でも、ページが
        // Response.json() で読む時点でpruneする。fetch経路と二重に当たっても
        // 既に空の配列を空にするだけなので安全（カウンタは経路別に数える）。
        try {
            const totoOrigResponseJson = Response.prototype.json;
            Response.prototype.json = function() {
                return totoOrigResponseJson.call(this).then(result => {
                    try {
                        if (result && typeof result === 'object' && totoHasAdKeys(result, 0)) {
                            totoStatPrune('response-json');
                            pruneAds(result);
                        }
                    } catch (e) {}
                    return result;
                });
            };
        } catch (e) {}

        // setterをすり抜けた初期データへの保険。読み込み直後の短時間だけ、
        // 初期応答オブジェクトをin-placeでpruneし直す（同じオブジェクトは一度だけ）。
        const totoEarlyPruned = new WeakSet();
        // 同じ文字列を毎tick走査しない。raw_player_responseは数百KBあり、
        // 50ms間隔のindexOfが読み込み中のメインスレッドを圧迫していた。
        const totoEarlySeenRaw = {};
        let totoEarlyTicks = 0;
        const totoEarlyTimer = setInterval(() => {
            totoEarlyTicks++;
            try {
                [window.ytInitialPlayerResponse, window.ytInitialData].forEach(obj => {
                    if (obj && typeof obj === 'object' && !totoEarlyPruned.has(obj)) {
                        totoEarlyPruned.add(obj);
                        totoStatPrune('early-poll');
                        pruneAds(obj);
                    }
                });
                const args = window.ytplayer && window.ytplayer.config && window.ytplayer.config.args;
                if (args) {
                    ['raw_player_response', 'player_response'].forEach(key => {
                        const raw = args[key];
                        if (typeof raw !== 'string' || totoEarlySeenRaw[key] === raw) return;
                        totoEarlySeenRaw[key] = raw;
                        if (raw.indexOf('adPlacements') >= 0 || raw.indexOf('playerAds') >= 0) {
                            const parsed = totoOrigJsonParse(raw);
                            pruneAds(parsed);
                            args[key] = JSON.stringify(parsed);
                            totoEarlySeenRaw[key] = args[key];
                            totoStatPrune('early-poll:ytplayer-args');
                        }
                    });
                }
            } catch (e) {}
            if (totoEarlyTicks >= 100) clearInterval(totoEarlyTimer);
        }, 100);
    """

    private const val FETCH_HOOK_JS = """
        // [3] fetch/XHR フック。対象は youtubei の player / next / reel_watch_sequence のみ。
        // ADUNIT書換えはplayer要求だけ（別フラグ）。応答pruneは3経路とも行う。
        const origFetch = window.fetch;
        const TOTO_PRUNE_URL = /youtubei\/v1\/(player|next|reel_watch_sequence)/;
        const TOTO_PLAYER_URL = /youtubei\/v1\/player/;
        function rewritePlayerBody(body) {
            if (!__TOTO_ADUNIT__) return body;
            const changed = (typeof body === 'string')
                ? body.replace('"clientScreen":"WATCH"', '"clientScreen":"ADUNIT"') : body;
            if (changed !== body) { try { window.__totoAdStats.adunitRewrites++; } catch (e) {} }
            return changed;
        }
        window.fetch = async function(...args) {
            const reqUrl = typeof args[0] === 'string' ? args[0] : (args[0] instanceof URL ? args[0].href : (args[0]?.url || ''));
            if (TOTO_PLAYER_URL.test(reqUrl)) {
                try {
                    if (args[1] && typeof args[1].body === 'string') {
                        args[1] = Object.assign({}, args[1], { body: rewritePlayerBody(args[1].body) });
                    } else if (args[0] instanceof Request && !args[1]) {
                        const text = await args[0].clone().text();
                        const changed = rewritePlayerBody(text);
                        if (changed !== text) args[0] = new Request(args[0], { body: changed });
                    }
                } catch (e) {}
            }
            const res = await origFetch.apply(this, args);
            if (TOTO_PRUNE_URL.test(reqUrl)) {
                try {
                    // 広告キー名を含まない応答はparseも再構築もせず元のResponseを返す。
                    // next応答は大きく、毎回clone+parse+stringifyすると遷移が遅れる。
                    const text = await res.clone().text();
                    if (!totoTextMayHaveAds(text)) {
                        try { window.__totoAdStats.fetchCleanResponses++; } catch (e) {}
                        return res;
                    }
                    const json = totoOrigJsonParse(text);
                    totoStatPrune('fetch:' + (reqUrl.match(TOTO_PRUNE_URL) || [])[1]);
                    pruneAds(json);
                    const headers = new Headers(res.headers);
                    headers.delete('content-length');
                    return new Response(JSON.stringify(json), {
                        status: res.status, statusText: res.statusText, headers: headers
                    });
                } catch (e) {}
            }
            return res;
        };
        // XHR経路（fetchを使わない取得）の穴埋め。応答テキストを差し替える。
        const origXhrOpen = XMLHttpRequest.prototype.open;
        const origXhrSend = XMLHttpRequest.prototype.send;
        XMLHttpRequest.prototype.open = function(method, url) {
            this.__totoPruneUrl = (typeof url === 'string' && TOTO_PRUNE_URL.test(url)) ? url : null;
            return origXhrOpen.apply(this, arguments);
        };
        XMLHttpRequest.prototype.send = function(body) {
            try {
                if (this.__totoPruneUrl && TOTO_PLAYER_URL.test(this.__totoPruneUrl) && typeof body === 'string') {
                    body = rewritePlayerBody(body);
                }
                if (this.__totoPruneUrl) {
                    const xhr = this;
                    xhr.addEventListener('readystatechange', function() {
                        if (xhr.readyState !== 4) return;
                        try {
                            if (xhr.responseType && xhr.responseType !== 'text' && xhr.responseType !== 'json') return;
                            const text = xhr.responseText;
                            if (!text || !totoTextMayHaveAds(text)) return;
                            const json = totoOrigJsonParse(text);
                            totoStatPrune('xhr:' + (xhr.__totoPruneUrl.match(TOTO_PRUNE_URL) || [])[1]);
                            pruneAds(json);
                            const pruned = JSON.stringify(json);
                            Object.defineProperty(xhr, 'responseText', { get: function() { return pruned; } });
                            if (xhr.responseType === 'json') {
                                Object.defineProperty(xhr, 'response', { get: function() { return json; } });
                            }
                        } catch (e) {}
                    });
                }
            } catch (e) {}
            return origXhrSend.call(this, body);
        };
    """

    private const val SKIP_JS = """
        // [4] 広告が貫通した時の最後の砦: スキップを押し、押せなければミュートして末尾へ送る。
        let totoWasAd = false;
        function clickSkipButton() {
            const player = document.querySelector('.html5-video-player');
            const video = document.querySelector('video.html5-main-video') || document.querySelector('.html5-video-player video');
            const isAd = !!(player && (player.classList.contains('ad-showing') || player.classList.contains('ad-interrupting')));
            // 測定は立ち上がりエッジだけ数える（ポーリング回数を数えない）。
            if (isAd && !totoWasAd) { try { const st = window.__totoAdStats; st.adDetected++; if (!st.firstAdDetectedMs) st.firstAdDetectedMs = Math.round(performance.now()); } catch (e) {} }
            totoWasAd = isAd;
            if (isAd) {
                const skipBtn = document.querySelector('.ytp-ad-skip-button, .ytp-skip-ad-button, .ytp-ad-skip-button-modern, .ytp-ad-skip-button-container button');
                if (skipBtn) {
                    try { window.__totoAdStats.skipClicks++; } catch (e) {}
                    skipBtn.click();
                }
            }
            if (!video) return;
            if (isAd) {
                if (!video.muted) { video.muted = true; adMutedByUs = true; }
                if (isFinite(video.duration) && video.duration > 0 && video.currentTime < video.duration - 0.3) {
                    try {
                        video.currentTime = video.duration - 0.1;
                        window.__totoAdStats.seekAssists++;
                    } catch (e) {}
                }
            } else if (adMutedByUs) {
                video.muted = false;
                adMutedByUs = false;
            }
        }
    """

    private const val MEDIA_JS = """
        let adMutedByUs = false;
        // ==========================================================
        // [Auto-Resume Layer] (独立した安全弁・既存処理の後段に配置)
        // ==========================================================
        let lastUserActionTime = 0;
        let userIntent = null; // 'pause' | 'play' | 'interaction' | null

        // 1. ユーザー操作の検知 (UI構造変更に強い汎用的な監視)
        document.addEventListener('pointerdown', (e) => {
            // m.youtube の操作UIはplayer外にあることがあるため、画面タップは全てユーザー操作として扱う。
            lastUserActionTime = Date.now();
            const player = e.target.closest('.html5-video-player');
            if (player) {
                lastUserActionTime = Date.now();
                const playBtn = e.target.closest('.ytp-play-button, .ytp-large-play-button');
                if (playBtn) {
                    const video = document.querySelector('video.html5-main-video');
                    userIntent = video && !video.paused ? 'pause' : 'play';
                } else {
                    userIntent = 'interaction';
                }
            }
        }, true);

        // ネイティブ側（PiPボタン・通知）の再生/停止もユーザー操作として扱う。
        document.addEventListener('toto-user-intent', (e) => {
            lastUserActionTime = Date.now();
            userIntent = e.detail === 'pause' ? 'pause' : 'play';
        }, true);

        // 2. キーボード操作の検知 (入力フィールド除外)
        document.addEventListener('keydown', (e) => {
            const active = document.activeElement;
            if (active && (active.tagName === 'INPUT' || active.tagName === 'TEXTAREA' || active.isContentEditable)) {
                return;
            }
            if (e.code === 'Space' || e.key === ' ' || e.key === 'k') {
                lastUserActionTime = Date.now();
                const video = document.querySelector('video.html5-main-video');
                userIntent = video && !video.paused ? 'pause' : 'play';
            }
        }, true);

        // PiP対象videoの固定。PiP開始時点の主videoを明示的に保持し、PiP中は
        // その要素だけを再生維持の対象にする。PiP窓は小さく、サイズ・画面内比率の
        // 判定では対象を外して止まったままになるため、固定中は判定に依存しない。
        // 非アクティブなリールは固定対象でない限り決して蘇生させない。
        let pipPinActive = false;
        let pipPinnedVideo = null;
        function pinnedVideo() {
            if (pipPinnedVideo && pipPinnedVideo.isConnected) return pipPinnedVideo;
            const g = window.__totoBrowserInlinePipVideo;
            if (g && g instanceof HTMLVideoElement && g.isConnected) return g;
            return null;
        }
        // 固定した要素がDOMから外れたら（YouTubeが要素を差し替えた場合）、
        // 再生中・非ミュート・可視面積の大きい順に後継を選び、隔離属性も移す。
        function followPipReplacement() {
            if (!pipPinActive) return null;
            const current = pinnedVideo();
            if (current) { pipPinnedVideo = current; return current; }
            let best = null, bestScore = -1;
            document.querySelectorAll('video').forEach(v => {
                const r = v.getBoundingClientRect();
                let score = visibleRatio(v) * r.width * r.height;
                if (!v.paused && !v.ended) score += 1e12;
                if (!v.muted) score += 1e9;
                if (v.classList && v.classList.contains('html5-main-video')) score += 1e6;
                if (score > bestScore) { bestScore = score; best = v; }
            });
            if (!best) return null;
            document.querySelectorAll('[data-toto-pip-video]').forEach(e => e.removeAttribute('data-toto-pip-video'));
            let node = best;
            while (node && node.nodeType === 1) { node.setAttribute('data-toto-pip-ancestor', '1'); node = node.parentElement; }
            best.setAttribute('data-toto-pip-video', '1');
            pipPinnedVideo = best;
            window.__totoBrowserInlinePipVideo = best;
            return best;
        }
        // ネイティブ側（prepareInlinePipContent）から呼ばれる。PiPへ入る操作自体が
        // 「再生を続けたい」という意思表示なので、直前のタップ由来のpause推定は捨てる。
        window.__totoPinPipTarget = function(v) {
            if (v instanceof HTMLVideoElement) {
                pipPinnedVideo = v;
                window.__totoBrowserInlinePipVideo = v;
            }
            pipPinActive = true;
            userIntent = null;
            lastUserActionTime = 0;
            const target = pinnedVideo();
            if (target && target.paused && !target.ended) {
                try { target.play().catch(() => {}); } catch (e) {}
            }
        };
        window.__totoUnpinPipTarget = function() {
            pipPinActive = false;
            pipPinnedVideo = null;
        };

        // 自動再開の対象は「今見えている主video」だけに限定する。
        // ショートのフィードでは複数videoが存在し、YouTube自身が非アクティブな
        // リールをpauseする。それを蘇生させると停止→再生のループになるため、
        // 画面内比率・サイズ・ミュートで主videoを判定する。
        function visibleRatio(v) {
            const r = v.getBoundingClientRect();
            if (r.width <= 0 || r.height <= 0) return 0;
            const iw = Math.max(0, Math.min(r.right, window.innerWidth) - Math.max(r.left, 0));
            const ih = Math.max(0, Math.min(r.bottom, window.innerHeight) - Math.max(r.top, 0));
            return (iw * ih) / (r.width * r.height);
        }
        function isPrimaryVideo(v) {
            if (!(v instanceof HTMLVideoElement)) return false;
            if (pipPinActive) return v === pinnedVideo();
            if (v.muted && !adMutedByUs) return false;
            const r = v.getBoundingClientRect();
            if (r.width < 120 || r.height < 68) return false;
            return visibleRatio(v) >= 0.5;
        }
        function primaryVideo() {
            if (pipPinActive) return followPipReplacement();
            let best = null, bestScore = -1;
            document.querySelectorAll('video').forEach(v => {
                if (!isPrimaryVideo(v)) return;
                const r = v.getBoundingClientRect();
                const score = visibleRatio(v) * r.width * r.height;
                if (score > bestScore) { bestScore = score; best = v; }
            });
            return best;
        }

        // 3. pause イベントの監視と安全な復帰 (状態遷移ベース)
        document.addEventListener('pause', (e) => {
            const video = e.target;
            if (video.tagName !== 'VIDEO' || video.ended) return;
            if (pipPinActive) followPipReplacement();
            if (!isPrimaryVideo(video)) return;
            const isPinned = pipPinActive && video === pinnedVideo();

            const now = Date.now();
            const isRecentUserAction = (now - lastUserActionTime) < 3000;

            if (userIntent === 'pause') return;
            // PiP固定中は、PiPへ入る直前のタップを「止めたい意思」と推定しない。
            // 明示pauseはtoto-user-intent経由のuserIntent==='pause'だけが担う。
            if (isRecentUserAction && !isPinned) { userIntent = 'pause'; return; }

            const player = document.querySelector('.html5-video-player');
            if (player && (player.classList.contains('ad-showing') || player.classList.contains('ad-interrupting'))) return;

            const resume = () => {
                if (video.paused && !video.ended && !video.seeking && userIntent !== 'pause' && isPrimaryVideo(video)) {
                    const player = document.querySelector('.html5-video-player');
                    const isAd = player && (player.classList.contains('ad-showing') || player.classList.contains('ad-interrupting'));
                    if (!isAd) {
                        video.play().catch(() => {});
                    }
                }
            };
            setTimeout(resume, 400);
            // PiP遷移直後はYouTube側のpauseが遅れて届くことがあるため、固定中はもう一度だけ試す。
            if (isPinned) setTimeout(resume, 1400);
        }, true);

        // 4. PiP対象videoの再生状態をAndroidへ通知する。
        // ミュートの自動プレビューや小さな動画は「再生中」と数えない。実際の状態を毎回数え直す。
        let lastReportedPlaying = null;
        function isRealPlayback(v) {
            if (!(v instanceof HTMLVideoElement) || v.paused || v.ended || v.readyState < 2) return false;
            if (pipPinActive && v === pinnedVideo()) return true;
            if (v.muted && !adMutedByUs) return false;
            const r = v.getBoundingClientRect();
            return r.width >= 120 && r.height >= 68;
        }
        function notifyMediaState(force) {
            try {
                if (!window.TotoMediaBridge) return;
                const playing = Array.from(document.querySelectorAll('video')).some(isRealPlayback);
                if (!force && playing === lastReportedPlaying) return;
                lastReportedPlaying = playing;
                if (playing) window.TotoMediaBridge.onMediaPlay(document.title || 'メディア', location.href);
                else window.TotoMediaBridge.onMediaPause();
            } catch (_) {}
        }
        ['play', 'playing', 'pause', 'volumechange', 'emptied'].forEach(type => {
            document.addEventListener(type, (e) => {
                if (!(e.target instanceof HTMLVideoElement)) return;
                if ((type === 'play' || type === 'playing') && isPrimaryVideo(e.target)) userIntent = null;
                setTimeout(() => notifyMediaState(false), 0);
            }, true);
        });
        document.addEventListener('ended', (e) => {
            if (!(e.target instanceof HTMLVideoElement)) return;
            try {
                const playing = Array.from(document.querySelectorAll('video')).some(isRealPlayback);
                lastReportedPlaying = playing;
                if (window.TotoMediaBridge) {
                    if (playing) window.TotoMediaBridge.onMediaPlay(document.title || 'メディア', location.href);
                    else window.TotoMediaBridge.onMediaEnded();
                }
            } catch (_) {}
        }, true);
        // ホームから戻った時・SPA遷移後も実状態へ合わせ直す（再生中なら再通知）。
        setInterval(() => notifyMediaState(lastReportedPlaying === true), 2000);
        notifyMediaState(true);

        // 5. 保険のポーリング (状態遷移中の誤作動防止付き)
        setInterval(() => {
            const video = primaryVideo();
            if (!video || video.ended || !video.paused) return;
            if (userIntent === 'pause') return;
            if (video.seeking) return;

            const player = document.querySelector('.html5-video-player');
            const isAd = player && (player.classList.contains('ad-showing') || player.classList.contains('ad-interrupting'));
            if (isAd) return;

            video.play().catch(() => {});
        }, 2000);
        // 6. ショート自動送り (PiP中のみ)。
        // ショートは通常ループ再生でendedが来ないため、「終端近傍を観測した後に
        // 先頭へ巻き戻った」ことを終了とみなす。誤爆防止のため、PiP固定中・
        // /shorts/・終端観測が直近・クールダウン明け・明示pauseでない、を全て要求する。
        let shortsAutoAdvanceEnabled = __TOTO_SHORTS_AUTO_ADVANCE__;
        window.__totoSetShortsAutoAdvance = function(enabled) {
            shortsAutoAdvanceEnabled = !!enabled;
        };
        let advanceTrack = { video: null, src: '', lastTime: 0, nearEndAt: 0, duration: 0 };
        let advanceCooldownUntil = 0;
        function isShortsPage() {
            return location.pathname.indexOf('/shorts/') === 0;
        }
        function advanceToNextShort() {
            const now = Date.now();
            if (now < advanceCooldownUntil) return false;
            advanceCooldownUntil = now + 4000;
            advanceTrack.nearEndAt = 0;
            const beforeSrc = advanceTrack.src;
            const beforeVideo = pinnedVideo();
            let acted = false;
            // 1) 次のリール要素がDOMにあれば、そこへスクロールする（ページの仕組みに寄せる）。
            try {
                const active = document.querySelector(
                    'ytd-reel-video-renderer[is-active], ytm-reel-video-renderer[is-active], ' +
                    '[data-toto-pip-video]'
                );
                let node = active;
                // video要素から当たった場合はリール単位の祖先まで上がる。
                while (node && !/reel/i.test(node.tagName || '') && node.parentElement) node = node.parentElement;
                let next = node && node.nextElementSibling;
                while (next && next.getBoundingClientRect && next.getBoundingClientRect().height === 0) {
                    next = next.nextElementSibling;
                }
                if (next && next.scrollIntoView) {
                    next.scrollIntoView({ behavior: 'auto', block: 'start' });
                    acted = true;
                }
            } catch (e) {}
            // 2) 効いていなければ、ショートの次送りキー（ArrowDown）を送る。
            setTimeout(() => {
                const v = pinnedVideo() || primaryVideo();
                const changed = v && (v !== beforeVideo || (v.currentSrc || '') !== beforeSrc);
                if (!changed) {
                    try {
                        const opts = { key: 'ArrowDown', code: 'ArrowDown', keyCode: 40, which: 40, bubbles: true, cancelable: true };
                        document.dispatchEvent(new KeyboardEvent('keydown', opts));
                        document.dispatchEvent(new KeyboardEvent('keyup', opts));
                    } catch (e) {}
                }
                // 3) それでも変わらなければ、フィードのスクロール容器を1画面分送る。
                setTimeout(() => {
                    const v2 = pinnedVideo() || primaryVideo();
                    const changed2 = v2 && (v2 !== beforeVideo || (v2.currentSrc || '') !== beforeSrc);
                    if (!changed2 && v2) {
                        try {
                            let el = v2.parentElement;
                            while (el && el !== document.body) {
                                if (el.scrollHeight > el.clientHeight + 40 &&
                                    /(auto|scroll)/.test(getComputedStyle(el).overflowY)) break;
                                el = el.parentElement;
                            }
                            const target = (el && el !== document.body) ? el : (document.scrollingElement || document.documentElement);
                            target.scrollBy(0, Math.max(200, target.clientHeight || window.innerHeight));
                        } catch (e) {}
                    }
                    // 送った先が止まっていたら再生する（明示pause中は除く）。
                    setTimeout(() => {
                        const v3 = followPipReplacement() || pinnedVideo();
                        if (v3 && v3.paused && !v3.ended && userIntent !== 'pause') {
                            try { v3.play().catch(() => {}); } catch (e) {}
                        }
                    }, 700);
                }, 700);
            }, 700);
            return acted;
        }
        document.addEventListener('ended', (e) => {
            if (!shortsAutoAdvanceEnabled || !pipPinActive || !isShortsPage()) return;
            if (userIntent === 'pause') return;
            if (e.target === pinnedVideo()) advanceToNextShort();
        }, true);
        setInterval(() => {
            if (!shortsAutoAdvanceEnabled || !pipPinActive || !isShortsPage()) return;
            if (userIntent === 'pause') return;
            const video = pinnedVideo();
            if (!video) return;
            const player = document.querySelector('.html5-video-player');
            if (player && (player.classList.contains('ad-showing') || player.classList.contains('ad-interrupting'))) return;
            const duration = video.duration;
            const now = Date.now();
            if (!isFinite(duration) || duration < 3 || duration > 240) {
                advanceTrack = { video: video, src: video.currentSrc || '', lastTime: video.currentTime || 0, nearEndAt: 0, duration: 0 };
                return;
            }
            const src = video.currentSrc || '';
            if (advanceTrack.video !== video || advanceTrack.src !== src) {
                advanceTrack = { video: video, src: src, lastTime: video.currentTime || 0, nearEndAt: 0, duration: duration };
                return;
            }
            const t = video.currentTime || 0;
            if (!video.paused && t >= duration - 1.2) {
                advanceTrack.nearEndAt = now;
            }
            const wrapped = advanceTrack.nearEndAt > 0 && now - advanceTrack.nearEndAt < 3000 &&
                advanceTrack.lastTime >= duration - 1.5 && t < 1.0 &&
                advanceTrack.lastTime - t > duration - 2.5;
            advanceTrack.lastTime = t;
            advanceTrack.duration = duration;
            if (wrapped && !video.paused) advanceToNextShort();
        }, 400);
    """

    private const val SKIP_OBSERVERS_JS = """
        // 広告の開始は動画イベントで即検知する。DOM変更は1フレームに1回へまとめて負荷を抑える。
        ['loadedmetadata', 'durationchange', 'playing', 'timeupdate'].forEach(type => {
            document.addEventListener(type, clickSkipButton, true);
        });
        let skipScheduled = false;
        const observer = new MutationObserver(() => {
            if (skipScheduled) return;
            skipScheduled = true;
            requestAnimationFrame(() => { skipScheduled = false; clickSkipButton(); });
        });
        observer.observe(document.documentElement, { childList: true, subtree: true });
        setInterval(clickSkipButton, 500);
    """

    private const val RATE_JS = """
        // [6] 再生速度の維持。ページ読み込み直後から動き、Android側で選んだ現在の速度をブリッジで参照する。
        function totoWantedRate() {
            try {
                if (window.TotoMediaBridge && typeof window.TotoMediaBridge.getPlaybackRate === 'function') {
                    const r = Number(window.TotoMediaBridge.getPlaybackRate());
                    if (r > 0) return r;
                }
            } catch (e) {}
            return 0;
        }
        function keepRate(video) {
            if (!video || video.tagName !== 'VIDEO') return;
            const player = (video.closest && video.closest('.html5-video-player')) || document.getElementById('movie_player');
            if (player && (player.classList.contains('ad-showing') || player.classList.contains('ad-interrupting'))) return;
            const r = totoWantedRate();
            if (!r) return;
            try {
                if (player && typeof player.setPlaybackRate === 'function' && typeof player.getPlaybackRate === 'function' &&
                    Math.abs(player.getPlaybackRate() - r) > 0.001) {
                    player.setPlaybackRate(r);
                }
            } catch (e) {}
            try {
                if (Math.abs(video.defaultPlaybackRate - r) > 0.001) video.defaultPlaybackRate = r;
                if (Math.abs(video.playbackRate - r) > 0.001) video.playbackRate = r;
            } catch (e) {}
        }
        ['loadedmetadata', 'play', 'playing', 'ratechange', 'durationchange'].forEach(type => {
            document.addEventListener(type, e => keepRate(e.target), true);
        });
        setInterval(() => {
            const v = document.querySelector('video.html5-main-video') || document.querySelector('video');
            if (v && !v.paused) keepRate(v);
        }, 700);
    """

    private fun cssInstallJs(layers: Layers): String = if (layers.cosmeticCss) """
            const install = function() {
                if (!document.head || document.getElementById('__youtube_adblock_stealth_css')) return;
                const style = document.createElement('style');
                style.id = '__youtube_adblock_stealth_css';
                style.textContent = ${quote(GENERIC_HIDE_CSS)};
                document.head.appendChild(style);
            };
            install();
            if (!document.head) document.addEventListener('DOMContentLoaded', install, {once:true});
        """ else ""

    private fun youtubeJs(layers: Layers, shortsAutoAdvance: Boolean = true): String = buildString {
        append(STATS_JS)
        append(VISIBILITY_JS)
        append(PIP_VIEWPORT_JS)
        if (layers.serviceWorkerKill) append(SW_KILL_JS)
        if (layers.prune) {
            append(PRUNE_JS.replace("__TOTO_PLAYABILITY__", layers.playabilityCleanup.toString()))
            append(FETCH_HOOK_JS.replace("__TOTO_ADUNIT__", layers.adunitRewrite.toString()))
        }
        if (layers.skipAssist) append(SKIP_JS)
        append(MEDIA_JS.replace("__TOTO_SHORTS_AUTO_ADVANCE__", shortsAutoAdvance.toString()))
        if (layers.skipAssist) append(SKIP_OBSERVERS_JS)
        append(RATE_JS)
    }

    /**
     * YouTube文書専用スクリプト。document-startでページ側スクリプトより前に
     * 全フレームへ入るため、初回player応答にもpruneフックが間に合う。
     * 二重注入（フォールバック経路との重なり）では何もしない。
     */
    private fun buildYoutubeScript(layers: Layers, shortsAutoAdvance: Boolean = true): String = """
        (function() {
            if (window.__totoAdBlockInstalled) return;
            window.__totoAdBlockInstalled = true;
            ${cssInstallJs(layers)}
            ${youtubeJs(layers, shortsAutoAdvance)}
        })();
        """.trimIndent()

    /**
     * YouTube以外の文書向けはcosmetic CSSだけ。Google検索（ccTLD含む）と
     * YouTube（専用スクリプト側で入れる）には適用しない。
     */
    private fun buildGenericScript(layers: Layers): String {
        if (!layers.cosmeticCss) return ""
        return """
        (function() {
            const host = (location.hostname || '').toLowerCase();
            if (/(^|\.)google\.(com|net|org|[a-z]{2}|co\.[a-z]{2}|com\.[a-z]{2})$/.test(host)) return;
            if (/(^|\.)youtube\.com${'$'}/.test(host) || /(^|\.)youtube-nocookie\.com${'$'}/.test(host)) return;
            ${cssInstallJs(layers)}
        })();
        """.trimIndent()
    }

    /** DOCUMENT_START_SCRIPT未対応時のフォールバック（onPageStartedで評価する合体版）。 */
    fun fallbackScript(layers: Layers, shortsAutoAdvance: Boolean = true): String = """
        (function() {
            const host = (location.hostname || '').toLowerCase();
            const isYoutube = /(^|\.)youtube\.com${'$'}/.test(host) || /(^|\.)youtube-nocookie\.com${'$'}/.test(host);
            if (isYoutube) {
                if (window.__totoAdBlockInstalled) return;
                window.__totoAdBlockInstalled = true;
                ${cssInstallJs(layers)}
                ${youtubeJs(layers, shortsAutoAdvance)}
            } else {
                ${buildGenericScript(layers)}
            }
        })();
        """.trimIndent()

    private val YOUTUBE_ORIGIN_RULES = setOf(
        "https://youtube.com", "https://*.youtube.com",
        "https://youtube-nocookie.com", "https://*.youtube-nocookie.com"
    )

    /**
     * document-start登録。YouTube専用処理はYouTube originだけに絞り、
     * 他サイトにはcosmetic CSSだけを入れる。未対応端末ではfalseを返し、
     * 呼び出し側がonPageStartedで[fallbackScript]を評価する（初回応答には
     * 間に合わないが、SPA遷移以降の応答には効く）。
     * 登録はWebView生成時に固定されるため、広告トグルの切替は新規タブから反映される。
     */
    fun inject(webView: WebView, layers: Layers = Layers(), shortsAutoAdvance: Boolean = true): Boolean {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return false
        return runCatching {
            WebViewCompat.addDocumentStartJavaScript(webView, buildYoutubeScript(layers, shortsAutoAdvance), YOUTUBE_ORIGIN_RULES)
            val generic = buildGenericScript(layers)
            if (generic.isNotBlank()) {
                WebViewCompat.addDocumentStartJavaScript(webView, generic, setOf("*"))
            }
            true
        }.getOrDefault(false)
    }

    private fun quote(value: String): String =
        "'" + value.replace("\\", "\\\\").replace("'", "\\'")
            .replace("\n", "\\n").replace("\r", "\\r") + "'"
}
