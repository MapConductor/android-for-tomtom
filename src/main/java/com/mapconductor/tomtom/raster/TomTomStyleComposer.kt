package com.mapconductor.tomtom.raster

import com.mapconductor.core.map.BlankMapStyle
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * TomTom の browsing ベーススタイルへ「TomTom ラスタ地図（可視ベース）」と「自前マーカーラスタ」を
 * 注入した合成 style JSON を組み立て、`loadStyle` 可能なローカル `file://` URI を返すユーティリティ。
 *
 * ## 実機スパイクで確定した制約と、この構成の理由
 * TomTom Map Display SDK 1.26.7 には **実行時に source/layer を追加する公開 API が無い**ため、
 * マーカーラスタ層を足すにはスタイル全体を合成して `loadStyle` するしかない。さらに:
 *
 *  1. `loadStyle` は SDK オーバーレイ用の必須レイヤー（polyline-shape / polygon-shape / circle-shape /
 *     marker / route 等）がスタイルに存在することを要求する（無いと "Invalid layer mapping" で失敗）。
 *     → **フルの browsing スタイルをベースにする**必要がある。
 *  2. ただし browsing の **proprietary ベクタタイルは `file://` ロードでは描画されない**（SDK 内部の
 *     ベクタタイルプロバイダ依存）。→ 可視ベース地図として **TomTom のラスタ地図タイル**
 *     （`map/1/tile/basic/main/{z}/{x}/{y}.png`）を最下層に足す（ラスタは `file://` でも描画される）。
 *  3. その上に自前マーカーラスタ（ローカルタイルサーバ）を重ねる。
 *
 * ベーススタイル URL: `https://api.tomtom.com/style/1/style/25.2.*?key=...&map=gosdk/basic_street-light&...`
 * （実機 preloadedStyles と `DefaultStyleUriTransformer` より確認。`25.2.*` はワイルドカードで CDN が
 * 最新解決するため SDK パッチ更新に追随不要）。返却 JSON はキー埋め込み済み・MapLibre 互換 v8。
 *
 * NOTE(security): 生成 JSON には API キーが平文で含まれる。書き出しは必ずアプリ private cacheDir に
 * 限定し、URL/内容をログやリポジトリへ出力しないこと（[[no-hardcoded-secrets]]）。
 */
object TomTomStyleComposer {
    private const val TAG = "TomTomStyleComposer"

    /** browsing / light フルスタイルの実 URL テンプレート（%s = API キー）。SDK 必須レイヤーを含む。 */
    private const val BROWSING_STYLE_URL =
        "https://api.tomtom.com/style/1/style/25.2.*" +
            "?key=%s&map=gosdk/basic_street-light" +
            "&traffic_incidents=gosdk/incidents_light&traffic_flow=gosdk/flow_relative-light" +
            "&hillshade=2-test/hillshade_dem-light"

    /** 可視ベースに使う TomTom ラスタ地図タイル（basic/main）テンプレート（%s = API キー）。 */
    private const val BASE_RASTER_TILES = "https://api.tomtom.com/map/1/tile/basic/main/{z}/{x}/{y}.png?key=%s"

    /**
     * The browsing style's skeleton, kept so a map with no network still has
     * the SDK layers it insists on. Private cache only: the JSON carries the
     * API key.
     */
    private const val BASE_STYLE_CACHE_FILE = "tomtom_base_style.json"

    private const val TILE_SIZE = 256

    /** 合成スタイルに載せる自前ラスタレイヤー1枚分の指定。 */
    data class RasterSpec(
        val id: String,
        val tilesUrl: String,
        val opacity: Double,
        val tileSize: Int = TILE_SIZE,
        // ソースの minzoom/maxzoom。特に maxzoom を設定するとそれ以上のズームでは
        // maxzoom タイルをオーバーズーム表示するため、実タイルが無い高ズームでの
        // 404（＝歯抜け）を防げる。null なら未指定（全ズームで実タイルを要求）。
        val minZoom: Int? = null,
        val maxZoom: Int? = null,
    )

    /**
     * 合成スタイル（フル browsing + ラスタベース + 任意のラスタレイヤー群）を生成し、その `file://` URI を返す。
     * マーカータイル・GroundImage など複数のラスタレイヤーを [layers] の順（＝下→上）で重ねられる。
     *
     * @param apiKey TomTom API キー
     * @param cacheDir 書き出し先（アプリ private `context.cacheDir`）
     * @param layers 追加するラスタレイヤー群（tiles URL テンプレートは `{z}/{x}/{y}` を含むローカルサーバ URL）
     */
    suspend fun composeRasterStyle(
        apiKey: String,
        cacheDir: File,
        layers: List<RasterSpec>,
        outFile: File = File(cacheDir, "tomtom_composed_style.json"),
        // [TomTomMapDesign.None]: ベースマップを描かない（本文のコメント参照）。
        withoutBasemap: Boolean = false,
    ): Uri? =
        composeStackedRasterStyle(
            apiKey = apiKey,
            cacheDir = cacheDir,
            belowOverlays = emptyList(),
            aboveOverlays = layers,
            outFile = outFile,
            withoutBasemap = withoutBasemap,
        )

    /**
     * [composeRasterStyle] の、重なり順を指定できる版。
     *
     * - [belowOverlays]: アプリのラスター（RasterLayerState）。重なり順の決まり
     *   （ラスター < GroundImage < ポリゴン < サークル < ポリライン < マーカー）でいちばん下の帯なので、
     *   SDK のオーバーレイ用レイヤー（polygon-shape など）とベースマップのラベルより**下**へ、
     *   渡された順（下→上）に入れる。
     * - [polylineTiles]: SDK 自身のポリラインのタイル（下→上）。スタイルの全レイヤー（ベースマップの
     *   道路・ラベルも含む）の上、マーカーのタイルの下へ。TomTom のスタイルは最初の symbol の後ろにも
     *   道路の line レイヤーが続くので、ラベルの前に入れると道路のタイルが地図の道路に覆われて見えなかった。
     * - [aboveOverlays]: マーカーのタイル。マーカーの帯なのでスタイルの末尾（最前面）へ。
     *
     * 以前はどちらも末尾に積んでいたため、アプリのラスターがポリゴン・ポリライン・
     * GroundImage（いずれも SDK のオーバーレイ）を覆っていた。
     */
    internal suspend fun composeStackedRasterStyle(
        apiKey: String,
        cacheDir: File,
        belowOverlays: List<RasterSpec>,
        aboveOverlays: List<RasterSpec>,
        outFile: File,
        withoutBasemap: Boolean,
        polylineTiles: List<RasterSpec> = emptyList(),
    ): Uri? =
        withContext(Dispatchers.IO) {
            // The SDK will not take a style that has none of its own layers
            // (it reverts to its default), so every composed style is built
            // on the browsing style's skeleton -- which lives on
            // api.tomtom.com. Keeping the last copy on disk is what lets the
            // map come up at all with no network: the skeleton is reused and
            // only the raster layers on top, which are served from the
            // device, are drawn.
            val cachedBase = File(cacheDir, BASE_STYLE_CACHE_FILE)
            val baseJson =
                fetch(String.format(BROWSING_STYLE_URL, apiKey))
                    ?.also { runCatching { cachedBase.writeText(it) } }
                    ?: cachedBase.takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }
                    ?: run {
                        Log.e(TAG, "Failed to fetch base style JSON and no cached copy")
                        return@withContext null
                    }

            val root =
                try {
                    JSONObject(baseJson)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to parse base style JSON", e)
                    return@withContext null
                }

            val sources = root.optJSONObject("sources") ?: JSONObject().also { root.put("sources", it) }
            val styleLayers = root.optJSONArray("layers") ?: JSONArray().also { root.put("layers", it) }
            if (withoutBasemap) {
                // browsing スタイルを骨組みのまま残し（この SDK は自前のレイヤーを持たない
                // スタイルを渡すと既定スタイルへ戻る）、background 以外の全レイヤーを
                // 非表示にする。TomTom のタイルは取得されず、ラスタは背景色の上に載る。
                // この SDK は読み込み後に自分のレイヤーの visibility を戻す（実測: 非表示だけでは
                // ベースマップが残った。iOS 版はそれで消える）ので、不透明度も 0 にする。
                for (i in 0 until styleLayers.length()) {
                    val layer = styleLayers.optJSONObject(i) ?: continue
                    val type = layer.optString("type")
                    if (type == "background") {
                        layer.put("paint", JSONObject().put("background-color", BlankMapStyle.BACKGROUND_COLOR))
                        continue
                    }
                    val layout = layer.optJSONObject("layout") ?: JSONObject().also { layer.put("layout", it) }
                    layout.put("visibility", "none")
                    val paint = layer.optJSONObject("paint") ?: JSONObject().also { layer.put("paint", it) }
                    when (type) {
                        "fill" -> paint.put("fill-opacity", 0)
                        "line" -> paint.put("line-opacity", 0)
                        "symbol" -> {
                            paint.put("text-opacity", 0)
                            paint.put("icon-opacity", 0)
                        }
                        "raster" -> paint.put("raster-opacity", 0)
                        "fill-extrusion" -> paint.put("fill-extrusion-opacity", 0)
                        "circle" -> {
                            paint.put("circle-opacity", 0)
                            paint.put("circle-stroke-opacity", 0)
                        }
                        "heatmap" -> paint.put("heatmap-opacity", 0)
                        "hillshade" -> paint.put("hillshade-exaggeration", 0)
                    }
                }
            } else {
                sources
                    .put(
                        "mc-base-raster",
                        rasterSource(String.format(BASE_RASTER_TILES, apiKey), TILE_SIZE, null, null),
                    )

                // 可視ベース地図（ラスタ）は最下層付近（"background" の直後）に挿入し、
                // ラベル/オーバーレイ/マーカーがその上に来るようにする。
                val baseLayer = rasterLayer("mc-base-raster-layer", "mc-base-raster", 1.0)
                val insertAt =
                    if (styleLayers.length() > 0 &&
                        styleLayers.optJSONObject(0)?.optString("type") == "background"
                    ) {
                        1
                    } else {
                        0
                    }
                insertLayerAt(styleLayers, insertAt, baseLayer)
            }

            // アプリのラスター: SDK のオーバーレイ用レイヤーとラベルの下へ、渡された順に。
            var insertBelow = overlayOrLabelIndex(styleLayers)
            belowOverlays.forEachIndexed { index, spec ->
                val sourceId = "mc-raster-src-$index"
                sources.put(sourceId, rasterSource(spec.tilesUrl, spec.tileSize, spec.minZoom, spec.maxZoom))
                insertLayerAt(styleLayers, insertBelow, rasterLayer("mc-raster-layer-$index", sourceId, spec.opacity))
                insertBelow++
            }
            // ポリラインのタイル: ベースマップの全レイヤーの上へ順に。
            polylineTiles.forEachIndexed { i, spec ->
                val index = belowOverlays.size + i
                val sourceId = "mc-raster-src-$index"
                sources.put(sourceId, rasterSource(spec.tilesUrl, spec.tileSize, spec.minZoom, spec.maxZoom))
                styleLayers.put(rasterLayer("mc-raster-layer-$index", sourceId, spec.opacity))
            }
            // マーカーのタイル: 最前面（末尾）へ順に重ねる。
            aboveOverlays.forEachIndexed { i, spec ->
                val index = belowOverlays.size + polylineTiles.size + i
                val sourceId = "mc-raster-src-$index"
                sources.put(sourceId, rasterSource(spec.tilesUrl, spec.tileSize, spec.minZoom, spec.maxZoom))
                styleLayers.put(rasterLayer("mc-raster-layer-$index", sourceId, spec.opacity))
            }

            try {
                outFile.writeText(root.toString())
            } catch (e: Exception) {
                Log.e(TAG, "Failed to write composed style", e)
                return@withContext null
            }
            Log.i(
                TAG,
                "Composed style written (${outFile.length()} bytes, ${styleLayers.length()} layers, " +
                    "${belowOverlays.size + polylineTiles.size + aboveOverlays.size} raster)",
            )
            Uri.fromFile(outFile)
        }

    /**
     * この SDK は宣言した `tileSize` の**倍の大きさ**でタイルを敷く。
     *
     * MapConductor の `tileSize` は「タイル 1 枚が覆うレイアウト単位」で、MapLibre は
     * そのとおりに敷く。同じスタイル JSON を渡しているのに、この SDK は 1 段粗いズームの
     * タイルを取ってきて 2 倍に引き伸ばす。
     *
     * 実測（GeoJSON Layer ページ、地図ズーム 13、`tileSize` 512、Lenovo 実機）:
     * MapLibre / MapTiler / Longdo が線 6px なのに対し TomTom だけ 12px。
     * iOS でも同じ倍率（MapLibre 18px に対し TomTom 35px）で、要求されるタイルが
     * z=12 ではなく z=11 になっていることまで確認してある。半分を宣言すると揃う。
     *
     * **ここを外すと GeoJSON レイヤ・ヒートマップ・タイル方式マーカーが揃って 2 倍に
     * 描かれる**（線が異常に太く、しかもぼやける）。
     * ios-for-tomtom の `TomTomStyleComposer.tileSizeScale` と同じ扱い。
     */
    private const val TILE_SIZE_SCALE = 2

    private fun rasterSource(
        tilesUrl: String,
        tileSize: Int,
        minZoom: Int?,
        maxZoom: Int?,
    ): JSONObject =
        JSONObject().apply {
            put("type", "raster")
            put("tiles", JSONArray().put(tilesUrl))
            put("tileSize", (tileSize / TILE_SIZE_SCALE).coerceAtLeast(1))
            minZoom?.let { put("minzoom", it) }
            // maxzoom を設定すると、それ以上のズームでは maxzoom タイルをスケールして
            // 表示する（オーバーズーム）ため、実タイルが無い高ズームでの歯抜けを防ぐ。
            maxZoom?.let { put("maxzoom", it) }
        }

    private fun rasterLayer(
        id: String,
        source: String,
        opacity: Double,
    ): JSONObject =
        JSONObject().apply {
            put("id", id)
            put("type", "raster")
            put("source", source)
            put("paint", JSONObject().put("raster-opacity", opacity))
        }

    /**
     * アプリのラスターを入れる位置: ベースマップのラベル（symbol）か SDK のオーバーレイ用レイヤー
     * （polygon-shape / polyline-shape / circle-shape / marker / route など）のうち最初のもの。
     * どちらも無ければ末尾。
     */
    private fun overlayOrLabelIndex(layers: JSONArray): Int {
        for (i in 0 until layers.length()) {
            val layer = layers.optJSONObject(i) ?: continue
            val id = layer.optString("id")
            if (layer.optString("type") == "symbol" || SDK_OVERLAY_LAYER_HINTS.any { id.contains(it) }) return i
        }
        return layers.length()
    }

    private val SDK_OVERLAY_LAYER_HINTS = listOf("shape", "marker", "route")

    /** JSONArray への位置指定挿入（org.json は insert が無いため末尾に足してからシフト）。 */
    private fun insertLayerAt(
        layers: JSONArray,
        index: Int,
        layer: JSONObject,
    ) {
        layers.put(layer)
        for (i in layers.length() - 1 downTo index + 1) {
            layers.put(i, layers.get(i - 1))
        }
        layers.put(index, layer)
    }

    private fun fetch(url: String): String? =
        try {
            (URL(url).openConnection() as HttpURLConnection).run {
                connectTimeout = 15_000
                readTimeout = 15_000
                requestMethod = "GET"
                setRequestProperty("User-Agent", "MapConductor")
                try {
                    if (responseCode in 200..299) {
                        inputStream.bufferedReader().use { it.readText() }
                    } else {
                        Log.e(TAG, "Base style fetch HTTP $responseCode")
                        null
                    }
                } finally {
                    disconnect()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Base style fetch error", e)
            null
        }
}
