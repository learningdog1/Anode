package com.nodeseek.app.ui.mail

import android.annotation.SuppressLint
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import com.nodeseek.app.ui.theme.NodePulseThemeTokens
import com.nodeseek.app.ui.theme.PurePitchBlack
import org.jsoup.Jsoup
import org.jsoup.nodes.DataNode
import org.jsoup.nodes.Element
import java.io.ByteArrayInputStream
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

private val ALLOWED_IMAGE_EXTENSIONS = setOf(
    "png",
    "jpg",
    "jpeg",
    "gif",
    "webp",
    "svg",
    "bmp",
    "ico",
    "avif",
)

private val ALLOWED_EXTERNAL_SCHEMES = setOf("http", "https", "mailto")

private data class SeekMailWebRenderSignature(
    val themedHtml: String,
    val allowRemoteImages: Boolean,
    val isDark: Boolean,
    val backgroundArgb: Int,
)

private class SeekMailWebBridgeState(
    @Volatile var allowRemoteImages: Boolean,
    @Volatile var onExternalUrlClick: (String) -> Unit,
    var lastSignature: SeekMailWebRenderSignature? = null,
)

/**
 * Isolated, privacy-first HTML email renderer Composable.
 *
 * Security & Session Isolation Guarantees:
 * - JavaScript, DOM storage, file/content access, and multi-window popups are strictly disabled.
 * - NEVER modifies global `CookieManager.getInstance().setAcceptCookie(...)` (which is process-wide
 *   and would break NodeSeek forum sessions).
 * - Blocks remote `http`/`https` requests inside `shouldInterceptRequest` unless
 *   [allowRemoteImages] is explicitly enabled AND the request targets an image resource.
 * - Routes `http://`, `https://`, and `mailto:` link taps to [onExternalUrlClick] and blocks all
 *   other URI schemes (`javascript:`, `file:`, `intent:`, `content:`, etc.).
 */
@SuppressLint("ClickableViewAccessibility")
@Composable
fun SeekMailWebView(
    sanitizedBodyHtml: String,
    allowRemoteImages: Boolean,
    purePitchAmoled: Boolean,
    fontScale: Float,
    onExternalUrlClick: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isDark = NodePulseThemeTokens.isDark
    val colorScheme = MaterialTheme.colorScheme
    val backgroundColor = if (isDark && purePitchAmoled) PurePitchBlack else colorScheme.background
    val surfaceContainerColor = colorScheme.surfaceContainerLow
    val onSurfaceColor = colorScheme.onSurface
    val onSurfaceVariantColor = colorScheme.onSurfaceVariant
    val primaryColor = colorScheme.primary
    val outlineColor = colorScheme.outlineVariant

    if (LocalInspectionMode.current) {
        val previewLines = remember(sanitizedBodyHtml) {
            extractPreviewLinesFromHtml(sanitizedBodyHtml)
        }
        Column(
            modifier = modifier
                .fillMaxWidth()
                .background(backgroundColor)
                .padding(horizontal = 4.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            previewLines.forEach { block ->
                when (block.kind) {
                    PreviewHtmlBlockKind.HEADING -> Text(
                        text = block.text,
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontWeight = FontWeight.Bold,
                            fontSize = (16f * fontScale).sp,
                        ),
                        color = onSurfaceColor,
                    )
                    PreviewHtmlBlockKind.CODE -> Text(
                        text = block.text,
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = (15f * fontScale).sp,
                            letterSpacing = 2.sp,
                        ),
                        color = primaryColor,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(surfaceContainerColor)
                            .border(0.8.dp, outlineColor.copy(alpha = 0.7f), RoundedCornerShape(10.dp))
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                    )
                    PreviewHtmlBlockKind.QUOTE -> Text(
                        text = block.text,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontSize = (13.5f * fontScale).sp,
                            lineHeight = (20f * fontScale).sp,
                        ),
                        color = onSurfaceVariantColor,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(surfaceContainerColor.copy(alpha = 0.75f))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                    PreviewHtmlBlockKind.PARAGRAPH -> Text(
                        text = block.text,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontSize = (14.5f * fontScale).sp,
                            lineHeight = (22f * fontScale).sp,
                        ),
                        color = onSurfaceColor,
                    )
                }
            }
        }
        return
    }

    val darkModePalette = remember(
        isDark,
        backgroundColor,
        surfaceContainerColor,
        onSurfaceColor,
        onSurfaceVariantColor,
        outlineColor,
    ) {
        if (isDark) {
            DarkModeEmailPalette(
                backgroundHex = backgroundColor.toCssHex(),
                surfaceContainerHex = surfaceContainerColor.toCssHex(),
                onSurfaceHex = onSurfaceColor.toCssHex(),
                onSurfaceVariantHex = onSurfaceVariantColor.toCssHex(),
                outlineHex = outlineColor.toCssHex(),
            )
        } else {
            null
        }
    }

    val normalizedBodyHtml by produceState<String?>(
        initialValue = if (sanitizedBodyHtml.isBlank()) "" else null,
        key1 = sanitizedBodyHtml,
        key2 = darkModePalette,
    ) {
        value = if (sanitizedBodyHtml.isBlank()) {
            ""
        } else {
            withContext(Dispatchers.Default) {
                normalizeEmailHtmlForMobileViewport(
                    sanitizedFragmentHtml = sanitizedBodyHtml,
                    darkModePalette = darkModePalette,
                )
            }
        }
    }

    val themedHtml = remember(
        normalizedBodyHtml,
        isDark,
        purePitchAmoled,
        fontScale,
        backgroundColor,
        surfaceContainerColor,
        onSurfaceColor,
        onSurfaceVariantColor,
        primaryColor,
        outlineColor,
    ) {
        normalizedBodyHtml?.let { bodyHtml ->
            wrapNormalizedEmailHtmlDocument(
                normalizedBodyHtml = bodyHtml,
                isDark = isDark,
                purePitchAmoled = purePitchAmoled,
                fontScale = fontScale,
                backgroundHex = backgroundColor.toCssHex(),
                surfaceContainerHex = surfaceContainerColor.toCssHex(),
                onSurfaceHex = onSurfaceColor.toCssHex(),
                onSurfaceVariantHex = onSurfaceVariantColor.toCssHex(),
                primaryHex = primaryColor.toCssHex(),
                outlineHex = outlineColor.toCssHex(),
            )
        }
    }

    var renderGeneration by remember { mutableIntStateOf(0) }

    val bridgeState = remember {
        SeekMailWebBridgeState(
            allowRemoteImages = allowRemoteImages,
            onExternalUrlClick = onExternalUrlClick,
        )
    }
    bridgeState.allowRemoteImages = allowRemoteImages
    bridgeState.onExternalUrlClick = onExternalUrlClick

    val targetSignature = remember(themedHtml, allowRemoteImages, isDark, backgroundColor) {
        themedHtml?.let { html ->
            SeekMailWebRenderSignature(
                themedHtml = html,
                allowRemoteImages = allowRemoteImages,
                isDark = isDark,
                backgroundArgb = backgroundColor.toArgb(),
            )
        }
    }

    key(renderGeneration) {
        AndroidView(
            modifier = modifier,
            factory = { context ->
                WebView(context).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    setBackgroundColor(backgroundColor.toArgb())
                    isVerticalScrollBarEnabled = true
                    isHorizontalScrollBarEnabled = false
                    overScrollMode = WebView.OVER_SCROLL_IF_CONTENT_SCROLLS

                    // Only adjust third-party cookies for this isolated WebView instance; never call
                    // CookieManager.getInstance().setAcceptCookie(false) which mutates process-wide state.
                    runCatching {
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
                    }

                    settings.apply {
                        javaScriptEnabled = false
                        allowFileAccess = false
                        allowContentAccess = false
                        domStorageEnabled = false
                        cacheMode = WebSettings.LOAD_NO_CACHE
                        setSupportMultipleWindows(false)
                        javaScriptCanOpenWindowsAutomatically = false
                        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        // Keep loadsImagesAutomatically = true so inline data:image/* URIs always render;
                        // remote HTTP/HTTPS images are blocked via blockNetworkImage + shouldInterceptRequest.
                        loadsImagesAutomatically = true
                        blockNetworkImage = !allowRemoteImages
                        useWideViewPort = true
                        loadWithOverviewMode = true
                        textZoom = 100
                        setSupportZoom(true)
                        builtInZoomControls = true
                        displayZoomControls = false
                        layoutAlgorithm = WebSettings.LayoutAlgorithm.TEXT_AUTOSIZING
                    }

                    if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
                        WebSettingsCompat.setAlgorithmicDarkeningAllowed(settings, isDark)
                    }

                    // Keep vertical scrolling and pinch-zoom gestures responsive inside the WebView.
                    setOnTouchListener { v, _ ->
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                        false
                    }

                    webChromeClient = WebChromeClient()

                    webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?,
                        ): WebResourceResponse? {
                            val uri = request?.url ?: return emptyBlockedWebResponse()
                            val scheme = uri.scheme?.lowercase(Locale.US).orEmpty()
                            return when (scheme) {
                                "about", "data" -> null
                                "http", "https" -> {
                                    if (bridgeState.allowRemoteImages && isAllowedRemoteImageRequest(request)) {
                                        null
                                    } else {
                                        emptyBlockedWebResponse()
                                    }
                                }
                                else -> emptyBlockedWebResponse()
                            }
                        }

                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest?,
                        ): Boolean {
                            val uri = request?.url ?: return true
                            val scheme = uri.scheme?.lowercase(Locale.US).orEmpty()
                            if (scheme in ALLOWED_EXTERNAL_SCHEMES) {
                                val targetUrl = uri.toString()
                                if (targetUrl.isNotBlank()) {
                                    bridgeState.onExternalUrlClick(targetUrl)
                                }
                            }
                            return true
                        }

                        override fun onRenderProcessGone(
                            view: WebView?,
                            detail: RenderProcessGoneDetail?,
                        ): Boolean {
                            bridgeState.lastSignature = null
                            view?.let { deadView ->
                                runCatching {
                                    deadView.stopLoading()
                                    (deadView.parent as? ViewGroup)?.removeView(deadView)
                                    deadView.destroy()
                                }
                            }
                            renderGeneration += 1
                            return true
                        }
                    }

                    if (targetSignature != null) {
                        bridgeState.lastSignature = targetSignature
                        loadDataWithBaseURL("about:blank", targetSignature.themedHtml, "text/html", "utf-8", null)
                    }
                }
            },
            update = { webView ->
                bridgeState.allowRemoteImages = allowRemoteImages
                bridgeState.onExternalUrlClick = onExternalUrlClick

                if (targetSignature != null && bridgeState.lastSignature != targetSignature) {
                    bridgeState.lastSignature = targetSignature
                    webView.stopLoading()
                    webView.setBackgroundColor(targetSignature.backgroundArgb)
                    webView.settings.apply {
                        loadsImagesAutomatically = true
                        blockNetworkImage = !allowRemoteImages
                    }
                    if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
                        WebSettingsCompat.setAlgorithmicDarkeningAllowed(webView.settings, isDark)
                    }
                    webView.loadDataWithBaseURL("about:blank", targetSignature.themedHtml, "text/html", "utf-8", null)
                }
            },
            onRelease = { webView ->
                runCatching {
                    webView.stopLoading()
                    webView.loadUrl("about:blank")
                    webView.clearHistory()
                    webView.removeAllViews()
                    webView.destroy()
                }
            },
        )
    }
}

internal data class DarkModeEmailPalette(
    val backgroundHex: String,
    val surfaceContainerHex: String,
    val onSurfaceHex: String,
    val onSurfaceVariantHex: String,
    val outlineHex: String,
)

internal fun buildThemedEmailHtmlDocument(
    sanitizedFragmentHtml: String,
    isDark: Boolean,
    purePitchAmoled: Boolean,
    fontScale: Float,
    backgroundHex: String,
    surfaceContainerHex: String,
    onSurfaceHex: String,
    onSurfaceVariantHex: String,
    primaryHex: String,
    outlineHex: String,
): String {
    val resolvedBg = if (isDark && purePitchAmoled) "#000000" else backgroundHex
    val darkPalette = if (isDark) {
        DarkModeEmailPalette(
            backgroundHex = resolvedBg,
            surfaceContainerHex = surfaceContainerHex,
            onSurfaceHex = onSurfaceHex,
            onSurfaceVariantHex = onSurfaceVariantHex,
            outlineHex = outlineHex,
        )
    } else {
        null
    }
    val bodyContent = if (sanitizedFragmentHtml.isBlank()) {
        ""
    } else {
        normalizeEmailHtmlForMobileViewport(
            sanitizedFragmentHtml = sanitizedFragmentHtml,
            darkModePalette = darkPalette,
        )
    }
    return wrapNormalizedEmailHtmlDocument(
        normalizedBodyHtml = bodyContent,
        isDark = isDark,
        purePitchAmoled = purePitchAmoled,
        fontScale = fontScale,
        backgroundHex = backgroundHex,
        surfaceContainerHex = surfaceContainerHex,
        onSurfaceHex = onSurfaceHex,
        onSurfaceVariantHex = onSurfaceVariantHex,
        primaryHex = primaryHex,
        outlineHex = outlineHex,
    )
}

internal fun wrapNormalizedEmailHtmlDocument(
    normalizedBodyHtml: String,
    isDark: Boolean,
    purePitchAmoled: Boolean,
    fontScale: Float,
    backgroundHex: String,
    surfaceContainerHex: String,
    onSurfaceHex: String,
    onSurfaceVariantHex: String,
    primaryHex: String,
    outlineHex: String,
): String {
    val clampedScale = fontScale.coerceIn(0.85f, 1.35f)
    val baseFontPx = (15.5f * clampedScale)
    val resolvedBg = if (isDark && purePitchAmoled) "#000000" else backgroundHex
    val colorSchemeValue = if (isDark) "dark" else "light"
    val bodyContent = normalizedBodyHtml

    return """
        <!DOCTYPE html>
        <html>
        <head>
          <meta charset="utf-8" />
          <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=3.0" />
          <meta name="color-scheme" content="$colorSchemeValue" />
          <style>
            :root {
              color-scheme: $colorSchemeValue;
            }
            *, *::before, *::after {
              box-sizing: border-box;
            }
            html, body {
              margin: 0 !important;
              padding: 0 !important;
              width: 100% !important;
              max-width: 100% !important;
              min-width: 0 !important;
              overflow-x: hidden !important;
              background-color: $resolvedBg !important;
              color: $onSurfaceHex;
              font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, "Noto Sans SC", "PingFang SC", sans-serif;
              font-size: ${String.format(Locale.US, "%.1f", baseFontPx)}px;
              line-height: 1.65;
              word-wrap: break-word;
              overflow-wrap: anywhere;
              word-break: break-word;
              -webkit-text-size-adjust: 100%;
            }
            body {
              padding: 12px 14px 28px 14px !important;
              box-sizing: border-box !important;
            }
            .np-mail-root {
              width: 100% !important;
              max-width: 100% !important;
              min-width: 0 !important;
              overflow-x: hidden !important;
            }
            a {
              color: $primaryHex;
              text-decoration: underline;
              word-break: break-word;
              overflow-wrap: anywhere;
            }
            img, svg, video, picture, canvas {
              max-width: 100% !important;
              height: auto !important;
            }
            table {
              max-width: 100% !important;
              min-width: 0 !important;
              border-collapse: collapse;
            }
            th, td {
              border-color: $outlineHex;
              word-break: break-word;
              overflow-wrap: anywhere;
              white-space: normal;
            }
            pre {
              max-width: 100% !important;
              white-space: pre-wrap !important;
              word-break: break-word !important;
              overflow-wrap: anywhere !important;
              overflow-x: auto;
              padding: 10px 12px;
              border-radius: 10px;
              background-color: $surfaceContainerHex;
              border: 1px solid $outlineHex;
              font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
              font-size: 0.88em;
              line-height: 1.5;
            }
            code {
              font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
              font-size: 0.9em;
              padding: 1px 5px;
              border-radius: 5px;
              background-color: $surfaceContainerHex;
              word-break: break-word;
              overflow-wrap: anywhere;
            }
            pre code {
              background: transparent;
              padding: 0;
            }
            blockquote {
              margin: 10px 0;
              padding: 8px 12px;
              border-left: 3px solid $primaryHex;
              background-color: $surfaceContainerHex;
              color: $onSurfaceVariantHex;
              border-radius: 0 8px 8px 0;
            }
            hr {
              border: none;
              border-top: 1px solid $outlineHex;
              margin: 14px 0;
            }
            h1, h2, h3, h4 {
              line-height: 1.35;
              margin: 0.8em 0 0.4em;
            }
          </style>
        </head>
        <body>
          <div class="np-mail-root">$bodyContent</div>
          <style>
            html, body {
              width: 100% !important;
              max-width: 100% !important;
              min-width: 0 !important;
              overflow-x: hidden !important;
            }
            html body .np-mail-root,
            html body .np-mail-root * {
              box-sizing: border-box !important;
              max-width: 100% !important;
              min-width: 0 !important;
            }
            html body .np-mail-root img,
            html body .np-mail-root svg,
            html body .np-mail-root video,
            html body .np-mail-root picture,
            html body .np-mail-root canvas {
              max-width: 100% !important;
              height: auto !important;
            }
            html body .np-mail-root table {
              max-width: 100% !important;
              min-width: 0 !important;
            }
            html body .np-mail-root table.np-mail-wide-table {
              width: 100% !important;
              table-layout: fixed !important;
              font-size: 0.92em;
            }
            html body .np-mail-root table.np-mail-wide-table th,
            html body .np-mail-root table.np-mail-wide-table td {
              padding: 6px 5px !important;
            }
            html body .np-mail-root th,
            html body .np-mail-root td {
              word-break: break-word !important;
              overflow-wrap: anywhere !important;
              white-space: normal !important;
            }
            html body .np-mail-root pre {
              max-width: 100% !important;
              white-space: pre-wrap !important;
              word-break: break-word !important;
              overflow-wrap: anywhere !important;
            }
            html body .np-mail-root a {
              word-break: break-word !important;
              overflow-wrap: anywhere !important;
            }
          </style>
        </body>
        </html>
    """.trimIndent()
}

private val MEDIA_TAGS = setOf("img", "svg", "video", "picture", "canvas")
private val TABLE_CELL_TAGS = setOf("td", "th", "col", "colgroup")
private val CSS_LENGTH_REGEX = Regex(
    """^\s*([0-9]+(?:\.[0-9]+)?)\s*(px|pt|pc|in|cm|mm|em|rem|vw|%)?\s*$""",
    RegexOption.IGNORE_CASE,
)
private val EMBEDDED_MIN_WIDTH_REGEX = Regex(
    """min-width\s*:\s*[^;}]+""",
    RegexOption.IGNORE_CASE,
)
private val EMBEDDED_NOWRAP_REGEX = Regex(
    """white-space\s*:\s*nowrap(?:\s*!important)?""",
    RegexOption.IGNORE_CASE,
)
private val EMBEDDED_FIXED_WIDTH_REGEX = Regex(
    """(?<![a-z0-9-])width\s*:\s*([0-9]+(?:\.[0-9]+)?)\s*(px|pt|cm|mm|in)(?:\s*!important)?""",
    RegexOption.IGNORE_CASE,
)

private val EMBEDDED_COLOR_DECL_REGEX = Regex(
    """(?<![a-z0-9-])(background-color|background|color|border-color)\s*:\s*([^;{}!]+?)(\s*!important)?(?=\s*[;{}]|$)""",
    RegexOption.IGNORE_CASE,
)

/**
 * Normalizes desktop-fixed email layouts (e.g. 600px wrapper tables, fixed cell widths,
 * `min-width`, `nowrap`, huge desktop side gutters, and wide multi-column data tables)
 * purely in Kotlin/Jsoup with zero JavaScript so HTML mails fit mobile screens cleanly.
 *
 * When [darkModePalette] is provided, also adapts hardcoded light-mode backgrounds
 * (`#fff`, `#f5f5f5`, `bgcolor="white"`) and low-contrast dark foreground colors
 * (`color: #222`, `<font color="#000">`) for comfortable dark / AMOLED readability while
 * preserving intentional saturated CTA buttons/badges.
 */
internal fun normalizeEmailHtmlForMobileViewport(
    sanitizedFragmentHtml: String,
    darkModePalette: DarkModeEmailPalette? = null,
): String {
    if (sanitizedFragmentHtml.isBlank()) return ""
    val doc = Jsoup.parseBodyFragment(sanitizedFragmentHtml)
    doc.outputSettings().prettyPrint(false)
    val body = doc.body()

    for (element in body.allElements) {
        if (element === body) continue
        val tag = element.tagName().lowercase(Locale.ROOT)

        if (tag == "style") {
            normalizeEmbeddedStyleBlock(element, darkModePalette)
            continue
        }

        if (element.hasAttr("nowrap")) {
            element.removeAttr("nowrap")
        }

        var removedOversizedMediaWidth = false
        if (element.hasAttr("width")) {
            val rawWidth = element.attr("width").trim()
            val parsed = parseCssLength(rawWidth)
            if (parsed != null) {
                when {
                    parsed.isPercent -> {
                        if (parsed.value > 100f) {
                            element.attr("width", "100%")
                        }
                    }
                    tag in MEDIA_TAGS -> {
                        if (parsed.approxPx > 260f) {
                            element.removeAttr("width")
                            element.removeAttr("height")
                            removedOversizedMediaWidth = true
                        }
                    }
                    tag == "table" -> {
                        if (parsed.approxPx > 260f) {
                            element.attr("width", "100%")
                        }
                    }
                    tag in TABLE_CELL_TAGS -> {
                        if (parsed.approxPx > 96f) {
                            element.removeAttr("width")
                        }
                    }
                    else -> {
                        if (parsed.approxPx > 260f) {
                            element.removeAttr("width")
                        }
                    }
                }
            }
        }

        var hasPreservedAccentBg = false
        if (darkModePalette != null) {
            if (element.hasAttr("bgcolor")) {
                val bgRgb = parseCssColor(element.attr("bgcolor"))
                if (bgRgb != null) {
                    val remapped = remapBackgroundForDarkMode(bgRgb, darkModePalette)
                    if (remapped != null) {
                        element.attr("bgcolor", remapped)
                    } else if (isPreservedAccentBackground(bgRgb)) {
                        hasPreservedAccentBg = true
                    }
                }
            }
            if (element.hasAttr("style")) {
                if (inlineStyleHasPreservedAccentBackground(element.attr("style"))) {
                    hasPreservedAccentBg = true
                }
            }
            if (element.hasAttr("color") && !hasPreservedAccentBg) {
                val fgRgb = parseCssColor(element.attr("color"))
                if (fgRgb != null) {
                    remapForegroundForDarkMode(fgRgb, darkModePalette)?.let { remapped ->
                        element.attr("color", remapped)
                    }
                }
            }
        }

        if (element.hasAttr("style")) {
            val normalizedStyle = normalizeInlineStyleForMobile(
                rawStyle = element.attr("style"),
                tag = tag,
                removedOversizedMediaWidth = removedOversizedMediaWidth,
                darkModePalette = darkModePalette,
                hasPreservedAccentBg = hasPreservedAccentBg,
            )
            if (normalizedStyle.isBlank()) {
                element.removeAttr("style")
            } else {
                element.attr("style", normalizedStyle)
            }
        }
    }

    // Mark wide leaf data tables (4+ non-empty columns or dense multi-column grids) so CSS
    // switches them to `table-layout: fixed; width: 100%` without harming 1–3 column layout tables.
    for (table in body.select("table")) {
        if (isWideLeafDataTable(table)) {
            table.addClass("np-mail-wide-table")
        }
    }

    return body.html()
}

private fun normalizeEmbeddedStyleBlock(
    styleElement: Element,
    darkModePalette: DarkModeEmailPalette?,
) {
    val rawCss = styleElement.data()
    if (rawCss.isBlank()) return
    var normalized = EMBEDDED_MIN_WIDTH_REGEX.replace(rawCss, "min-width: 0")
    normalized = EMBEDDED_NOWRAP_REGEX.replace(normalized, "white-space: normal")
    normalized = EMBEDDED_FIXED_WIDTH_REGEX.replace(normalized) { match ->
        val amount = match.groupValues[1].toFloatOrNull() ?: return@replace match.value
        val unit = match.groupValues[2].lowercase(Locale.ROOT)
        val approxPx = toApproxPx(amount, unit)
        if (approxPx > 260f) {
            "max-width: 100%; width: auto"
        } else {
            match.value.replace(Regex("""\s*!important""", RegexOption.IGNORE_CASE), "")
        }
    }
    if (darkModePalette != null) {
        normalized = EMBEDDED_COLOR_DECL_REGEX.replace(normalized) { match ->
            val prop = match.groupValues[1].lowercase(Locale.ROOT)
            val value = match.groupValues[2].trim()
            val important = match.groupValues[3]
            val rgb = parseCssColor(value) ?: return@replace match.value
            val remapped = when (prop) {
                "background-color", "background" -> remapBackgroundForDarkMode(rgb, darkModePalette)
                "color" -> remapForegroundForDarkMode(rgb, darkModePalette)
                "border-color" -> remapBorderForDarkMode(rgb, darkModePalette)
                else -> null
            } ?: return@replace match.value
            "$prop: $remapped$important"
        }
    }
    if (normalized != rawCss) {
        styleElement.childNodes().toList().forEach { it.remove() }
        styleElement.appendChild(DataNode(normalized))
    }
}

private fun normalizeInlineStyleForMobile(
    rawStyle: String,
    tag: String,
    removedOversizedMediaWidth: Boolean,
    darkModePalette: DarkModeEmailPalette? = null,
    hasPreservedAccentBg: Boolean = false,
): String {
    val declarations = splitCssDeclarations(rawStyle)
    if (declarations.isEmpty()) return ""

    var dropMediaHeight = removedOversizedMediaWidth
    val parsedPairs = declarations.mapNotNull { decl ->
        val colonIdx = decl.indexOf(':')
        if (colonIdx <= 0) return@mapNotNull null
        val prop = decl.substring(0, colonIdx).trim().lowercase(Locale.ROOT)
        val value = decl.substring(colonIdx + 1).trim()
        if (prop.isEmpty() || value.isEmpty()) return@mapNotNull null
        prop to value
    }

    if (tag in MEDIA_TAGS && !dropMediaHeight) {
        for ((prop, value) in parsedPairs) {
            if (prop == "width") {
                val cleaned = stripImportant(value)
                val len = parseCssLength(cleaned)
                if (len != null && !len.isPercent && len.approxPx > 260f) {
                    dropMediaHeight = true
                    break
                }
            }
        }
    }

    val kept = ArrayList<String>(parsedPairs.size)
    for ((prop, rawVal) in parsedPairs) {
        val cleanVal = stripImportant(rawVal)
        when (prop) {
            "min-width" -> {
                // Drop desktop min-width locks; CSS enforces min-width: 0.
            }

            "white-space" -> {
                val lower = cleanVal.lowercase(Locale.ROOT)
                when {
                    lower.contains("nowrap") -> { /* drop nowrap */ }
                    lower == "pre" -> kept.add("white-space: pre-wrap")
                    else -> kept.add("$prop: $cleanVal")
                }
            }

            "word-break" -> {
                if (!cleanVal.equals("keep-all", ignoreCase = true)) {
                    kept.add("$prop: $cleanVal")
                }
            }

            "width" -> {
                val lower = cleanVal.lowercase(Locale.ROOT)
                if (lower == "max-content" || lower == "min-content") {
                    // Drop intrinsic width locks that overflow mobile screens.
                } else {
                    val len = parseCssLength(cleanVal)
                    when {
                        len == null -> kept.add("width: $cleanVal")
                        len.isPercent -> {
                            kept.add(if (len.value > 100f) "width: 100%" else "width: $cleanVal")
                        }
                        tag == "table" -> {
                            if (len.approxPx > 260f) {
                                kept.add("width: 100%")
                            } else {
                                kept.add("width: $cleanVal")
                            }
                        }
                        tag in TABLE_CELL_TAGS -> {
                            if (len.approxPx <= 96f) {
                                kept.add("width: $cleanVal")
                            }
                        }
                        tag in MEDIA_TAGS -> {
                            if (len.approxPx <= 260f) {
                                kept.add("width: $cleanVal")
                            }
                        }
                        else -> {
                            if (len.approxPx <= 260f) {
                                kept.add("width: $cleanVal")
                            }
                        }
                    }
                }
            }

            "max-width" -> {
                val len = parseCssLength(cleanVal)
                when {
                    len == null -> kept.add("max-width: $cleanVal")
                    len.isPercent && len.value > 100f -> kept.add("max-width: 100%")
                    !len.isPercent && len.approxPx > 320f -> kept.add("max-width: 100%")
                    else -> kept.add("max-width: $cleanVal")
                }
            }

            "height" -> {
                if (tag in MEDIA_TAGS) {
                    if (!dropMediaHeight) {
                        kept.add("height: $cleanVal")
                    }
                } else {
                    kept.add("$prop: $rawVal")
                }
            }

            "padding-left", "padding-right" -> {
                val len = parseCssLength(cleanVal)
                if (len != null && !len.isPercent && len.approxPx > 24f) {
                    kept.add("$prop: 16px")
                } else {
                    kept.add("$prop: $rawVal")
                }
            }

            "margin-left", "margin-right" -> {
                val len = parseCssLength(cleanVal)
                if (len != null && !len.isPercent && len.approxPx > 24f) {
                    kept.add("$prop: 0px")
                } else {
                    kept.add("$prop: $rawVal")
                }
            }

            "padding" -> {
                kept.add("padding: ${clampHorizontalBoxShorthand(cleanVal, maxPx = 24f, clampedValue = "16px")}")
            }

            "margin" -> {
                kept.add("margin: ${clampHorizontalBoxShorthand(cleanVal, maxPx = 24f, clampedValue = "0px")}")
            }

            "background-color", "background" -> {
                val remapped = darkModePalette?.let { palette ->
                    parseCssColor(cleanVal)?.let { rgb ->
                        remapBackgroundForDarkMode(rgb, palette)
                    }
                }
                if (remapped != null) {
                    kept.add("$prop: $remapped")
                } else {
                    kept.add("$prop: $rawVal")
                }
            }

            "color" -> {
                val remapped = if (!hasPreservedAccentBg && darkModePalette != null) {
                    parseCssColor(cleanVal)?.let { rgb ->
                        remapForegroundForDarkMode(rgb, darkModePalette)
                    }
                } else {
                    null
                }
                if (remapped != null) {
                    kept.add("color: $remapped")
                } else {
                    kept.add("$prop: $rawVal")
                }
            }

            "border-color" -> {
                val remapped = darkModePalette?.let { palette ->
                    parseCssColor(cleanVal)?.let { rgb ->
                        remapBorderForDarkMode(rgb, palette)
                    }
                }
                if (remapped != null) {
                    kept.add("border-color: $remapped")
                } else {
                    kept.add("$prop: $rawVal")
                }
            }

            else -> kept.add("$prop: $rawVal")
        }
    }
    return kept.joinToString("; ")
}

private data class CssRgbColor(
    val r: Int,
    val g: Int,
    val b: Int,
    val alpha: Float = 1f,
) {
    val relativeLuminance: Double
        get() {
            fun linearize(channel: Int): Double {
                val s = channel / 255.0
                return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
            }
            return 0.2126 * linearize(r) + 0.7152 * linearize(g) + 0.0722 * linearize(b)
        }

    val saturation: Double
        get() {
            val maxC = max(r, max(g, b))
            val minC = min(r, min(g, b))
            if (maxC == 0) return 0.0
            return (maxC - minC).toDouble() / maxC.toDouble()
        }
}

private val NAMED_CSS_COLORS: Map<String, CssRgbColor> = mapOf(
    "white" to CssRgbColor(255, 255, 255),
    "snow" to CssRgbColor(255, 250, 250),
    "ivory" to CssRgbColor(255, 255, 240),
    "ghostwhite" to CssRgbColor(248, 248, 255),
    "whitesmoke" to CssRgbColor(245, 245, 245),
    "floralwhite" to CssRgbColor(255, 250, 240),
    "seashell" to CssRgbColor(255, 245, 238),
    "linen" to CssRgbColor(250, 240, 230),
    "beige" to CssRgbColor(245, 245, 220),
    "aliceblue" to CssRgbColor(240, 248, 255),
    "mintcream" to CssRgbColor(245, 255, 250),
    "azure" to CssRgbColor(240, 255, 255),
    "honeydew" to CssRgbColor(240, 255, 240),
    "lavenderblush" to CssRgbColor(255, 240, 245),
    "oldlace" to CssRgbColor(253, 245, 230),
    "cornsilk" to CssRgbColor(255, 248, 220),
    "lightyellow" to CssRgbColor(255, 255, 224),
    "lightgray" to CssRgbColor(211, 211, 211),
    "lightgrey" to CssRgbColor(211, 211, 211),
    "gainsboro" to CssRgbColor(220, 220, 220),
    "silver" to CssRgbColor(192, 192, 192),
    "black" to CssRgbColor(0, 0, 0),
    "dimgray" to CssRgbColor(105, 105, 105),
    "dimgrey" to CssRgbColor(105, 105, 105),
    "gray" to CssRgbColor(128, 128, 128),
    "grey" to CssRgbColor(128, 128, 128),
    "darkgray" to CssRgbColor(169, 169, 169),
    "darkgrey" to CssRgbColor(169, 169, 169),
    "darkslategray" to CssRgbColor(47, 79, 79),
    "darkslategrey" to CssRgbColor(47, 79, 79),
    "navy" to CssRgbColor(0, 0, 128),
    "darkblue" to CssRgbColor(0, 0, 139),
    "midnightblue" to CssRgbColor(25, 25, 112),
    "maroon" to CssRgbColor(128, 0, 0),
    "darkgreen" to CssRgbColor(0, 100, 0),
)

private val HEX_COLOR_REGEX = Regex("""^#([0-9a-fA-F]{3}|[0-9a-fA-F]{4}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$""")
private val RGB_FUNC_REGEX = Regex(
    """^rgba?\(\s*(\d{1,3})\s*[,\s]\s*(\d{1,3})\s*[,\s]\s*(\d{1,3})(?:\s*[,/]\s*([0-9.]+%?))?\s*\)$""",
    RegexOption.IGNORE_CASE,
)

private fun parseCssColor(raw: String): CssRgbColor? {
    val clean = stripImportant(raw).trim().lowercase(Locale.ROOT)
    if (clean.isEmpty() || clean == "transparent" || clean == "inherit" || clean == "currentcolor" || clean == "none") {
        return null
    }
    NAMED_CSS_COLORS[clean]?.let { return it }

    HEX_COLOR_REGEX.matchEntire(clean)?.let { m ->
        val hex = m.groupValues[1]
        return when (hex.length) {
            3 -> CssRgbColor(
                r = "${hex[0]}${hex[0]}".toInt(16),
                g = "${hex[1]}${hex[1]}".toInt(16),
                b = "${hex[2]}${hex[2]}".toInt(16),
            )
            4 -> CssRgbColor(
                r = "${hex[0]}${hex[0]}".toInt(16),
                g = "${hex[1]}${hex[1]}".toInt(16),
                b = "${hex[2]}${hex[2]}".toInt(16),
                alpha = "${hex[3]}${hex[3]}".toInt(16) / 255f,
            )
            6 -> CssRgbColor(
                r = hex.substring(0, 2).toInt(16),
                g = hex.substring(2, 4).toInt(16),
                b = hex.substring(4, 6).toInt(16),
            )
            8 -> CssRgbColor(
                r = hex.substring(0, 2).toInt(16),
                g = hex.substring(2, 4).toInt(16),
                b = hex.substring(4, 6).toInt(16),
                alpha = hex.substring(6, 8).toInt(16) / 255f,
            )
            else -> null
        }
    }

    RGB_FUNC_REGEX.matchEntire(clean)?.let { m ->
        val r = m.groupValues[1].toIntOrNull()?.coerceIn(0, 255) ?: return null
        val g = m.groupValues[2].toIntOrNull()?.coerceIn(0, 255) ?: return null
        val b = m.groupValues[3].toIntOrNull()?.coerceIn(0, 255) ?: return null
        val rawAlpha = m.groupValues[4]
        val alpha = when {
            rawAlpha.isEmpty() -> 1f
            rawAlpha.endsWith('%') -> (rawAlpha.dropLast(1).toFloatOrNull() ?: 100f) / 100f
            else -> rawAlpha.toFloatOrNull() ?: 1f
        }.coerceIn(0f, 1f)
        return CssRgbColor(r, g, b, alpha)
    }

    return null
}

private fun isPreservedAccentBackground(rgb: CssRgbColor): Boolean {
    if (rgb.alpha < 0.25f) return false
    val lum = rgb.relativeLuminance
    return rgb.saturation >= 0.30 && lum in 0.05..0.72
}

private fun inlineStyleHasPreservedAccentBackground(rawStyle: String): Boolean {
    for (decl in splitCssDeclarations(rawStyle)) {
        val colonIdx = decl.indexOf(':')
        if (colonIdx <= 0) continue
        val prop = decl.substring(0, colonIdx).trim().lowercase(Locale.ROOT)
        if (prop != "background-color" && prop != "background") continue
        val rgb = parseCssColor(decl.substring(colonIdx + 1)) ?: continue
        if (isPreservedAccentBackground(rgb)) return true
    }
    return false
}

private fun remapBackgroundForDarkMode(
    rgb: CssRgbColor,
    palette: DarkModeEmailPalette,
): String? {
    if (rgb.alpha < 0.15f) return null
    val lum = rgb.relativeLuminance
    val sat = rgb.saturation
    // Remap pure white / near-white and soft light-gray/pastel card surfaces to dark surfaces.
    return when {
        lum >= 0.92 && sat < 0.20 -> palette.backgroundHex
        lum >= 0.65 && (sat < 0.25 || lum >= 0.85) -> palette.surfaceContainerHex
        else -> null
    }
}

private fun remapForegroundForDarkMode(
    rgb: CssRgbColor,
    palette: DarkModeEmailPalette,
): String? {
    if (rgb.alpha < 0.15f) return null
    val lum = rgb.relativeLuminance
    if (lum >= 0.38) return null
    return if (rgb.saturation < 0.28) {
        if (lum < 0.14) palette.onSurfaceHex else palette.onSurfaceVariantHex
    } else {
        // Lighten dark saturated text (e.g. #0000EE links, #003366 headings) while keeping hue.
        val mix = 0.54
        val nr = (rgb.r + (255 - rgb.r) * mix).roundToInt().coerceIn(0, 255)
        val ng = (rgb.g + (255 - rgb.g) * mix).roundToInt().coerceIn(0, 255)
        val nb = (rgb.b + (255 - rgb.b) * mix).roundToInt().coerceIn(0, 255)
        String.format(Locale.US, "#%02X%02X%02X", nr, ng, nb)
    }
}

private fun remapBorderForDarkMode(
    rgb: CssRgbColor,
    palette: DarkModeEmailPalette,
): String? {
    if (rgb.alpha < 0.15f || rgb.saturation >= 0.25) return null
    val lum = rgb.relativeLuminance
    return if (lum > 0.78 || lum < 0.10) palette.outlineHex else null
}

private fun clampHorizontalBoxShorthand(
    value: String,
    maxPx: Float,
    clampedValue: String,
): String {
    val parts = value.trim().split(Regex("""\s+"""))
    if (parts.size !in 1..4) return value
    fun clampIfOversized(token: String): String {
        val len = parseCssLength(token)
        return if (len != null && !len.isPercent && len.approxPx > maxPx) clampedValue else token
    }
    return when (parts.size) {
        1 -> {
            val clampedH = clampIfOversized(parts[0])
            if (clampedH == parts[0]) value else "${parts[0]} $clampedH"
        }
        2 -> "${parts[0]} ${clampIfOversized(parts[1])}"
        3 -> "${parts[0]} ${clampIfOversized(parts[1])} ${parts[2]}"
        4 -> "${parts[0]} ${clampIfOversized(parts[1])} ${parts[2]} ${clampIfOversized(parts[3])}"
        else -> value
    }
}

private fun isWideLeafDataTable(table: Element): Boolean {
    if (table.select("table").size > 1) return false
    val rows = table.select("tr")
    if (rows.size < 2) return false
    var maxNonEmptyCols = 0
    for (row in rows) {
        val cells = row.children().filter {
            val t = it.tagName().lowercase(Locale.ROOT)
            t == "td" || t == "th"
        }
        val nonEmptyCount = cells.count { cell ->
            cell.text().replace("\u00A0", "").isNotBlank() || cell.selectFirst("img, svg") != null
        }
        if (nonEmptyCount > maxNonEmptyCols) {
            maxNonEmptyCols = nonEmptyCount
        }
    }
    return maxNonEmptyCols >= 4
}

private fun splitCssDeclarations(style: String): List<String> {
    val result = mutableListOf<String>()
    val current = StringBuilder()
    var inSingle = false
    var inDouble = false
    var parenDepth = 0
    for (ch in style) {
        when (ch) {
            '\'' -> if (!inDouble) inSingle = !inSingle
            '"' -> if (!inSingle) inDouble = !inDouble
            '(' -> if (!inSingle && !inDouble) parenDepth++
            ')' -> if (!inSingle && !inDouble && parenDepth > 0) parenDepth--
            ';' -> if (!inSingle && !inDouble && parenDepth == 0) {
                val item = current.toString().trim()
                if (item.isNotEmpty()) result.add(item)
                current.setLength(0)
                continue
            }
        }
        current.append(ch)
    }
    val trailing = current.toString().trim()
    if (trailing.isNotEmpty()) result.add(trailing)
    return result
}

private fun stripImportant(value: String): String =
    value.replace(Regex("""\s*!important\s*$""", RegexOption.IGNORE_CASE), "").trim()

private data class ParsedCssLength(
    val value: Float,
    val isPercent: Boolean,
    val approxPx: Float,
)

private fun parseCssLength(raw: String): ParsedCssLength? {
    val match = CSS_LENGTH_REGEX.matchEntire(raw) ?: return null
    val num = match.groupValues[1].toFloatOrNull() ?: return null
    val unit = match.groupValues[2].lowercase(Locale.ROOT)
    return if (unit == "%") {
        ParsedCssLength(value = num, isPercent = true, approxPx = 0f)
    } else {
        ParsedCssLength(value = num, isPercent = false, approxPx = toApproxPx(num, unit))
    }
}

private fun toApproxPx(value: Float, unit: String): Float = when (unit) {
    "", "px" -> value
    "pt" -> value * 1.333f
    "pc" -> value * 16f
    "em", "rem" -> value * 16f
    "in" -> value * 96f
    "cm" -> value * 37.8f
    "mm" -> value * 3.78f
    "vw" -> value * 4f
    else -> value
}

private fun isAllowedRemoteImageRequest(request: WebResourceRequest): Boolean {
    val acceptHeader = request.requestHeaders
        ?.entries
        ?.firstOrNull { it.key.equals("Accept", ignoreCase = true) }
        ?.value
    return isAllowedRemoteImageRequestParts(
        isForMainFrame = request.isForMainFrame,
        method = request.method,
        acceptHeader = acceptHeader,
        encodedPath = request.url?.encodedPath,
    )
}

internal fun isAllowedRemoteImageRequestParts(
    isForMainFrame: Boolean,
    method: String?,
    acceptHeader: String?,
    encodedPath: String?,
): Boolean {
    if (isForMainFrame) return false
    val trimmedMethod = method?.trim().orEmpty()
    if (trimmedMethod.isNotEmpty() && !trimmedMethod.equals("GET", ignoreCase = true)) {
        return false
    }

    val normalizedAccept = acceptHeader?.lowercase(Locale.US).orEmpty()
    if (
        normalizedAccept.contains("text/css") ||
        normalizedAccept.contains("text/html") ||
        normalizedAccept.contains("javascript")
    ) {
        return false
    }
    if (normalizedAccept.contains("image/")) {
        return true
    }

    val path = encodedPath?.lowercase(Locale.US).orEmpty()
    val extension = path.substringAfterLast('/', "").substringAfterLast('.', "")
    return extension in ALLOWED_IMAGE_EXTENSIONS
}

private fun emptyBlockedWebResponse(): WebResourceResponse =
    WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))

private fun Color.toCssHex(): String {
    val rgb = toArgb() and 0x00FFFFFF
    return String.format(Locale.US, "#%06X", rgb)
}

private enum class PreviewHtmlBlockKind {
    HEADING,
    CODE,
    QUOTE,
    PARAGRAPH,
}

private data class PreviewHtmlBlock(
    val kind: PreviewHtmlBlockKind,
    val text: String,
)

private fun extractPreviewLinesFromHtml(sanitizedHtml: String): List<PreviewHtmlBlock> {
    if (sanitizedHtml.isBlank()) return emptyList()
    val body = Jsoup.parseBodyFragment(sanitizedHtml).body()
    val blocks = mutableListOf<PreviewHtmlBlock>()
    for (el in body.children()) {
        val text = el.text().trim()
        if (text.isEmpty()) continue
        val kind = when (el.tagName().lowercase(Locale.US)) {
            "h1", "h2", "h3", "h4" -> PreviewHtmlBlockKind.HEADING
            "pre", "code" -> PreviewHtmlBlockKind.CODE
            "blockquote" -> PreviewHtmlBlockKind.QUOTE
            else -> PreviewHtmlBlockKind.PARAGRAPH
        }
        blocks += PreviewHtmlBlock(kind = kind, text = text)
    }
    if (blocks.isEmpty()) {
        val fallback = body.text().trim()
        if (fallback.isNotEmpty()) {
            blocks += PreviewHtmlBlock(PreviewHtmlBlockKind.PARAGRAPH, fallback)
        }
    }
    return blocks
}
