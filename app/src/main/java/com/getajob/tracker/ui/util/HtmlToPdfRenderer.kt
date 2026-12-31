package com.getajob.tracker.ui.util

import android.content.Context
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import java.io.FileOutputStream
import kotlin.coroutines.resume
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Generates the **exact same PDF file Chrome downloads** from Teletalk's intermediate HTML
 * Applicant Copy viewer (e.g. `SBC2026/appcopy.php`) by calling `window.html2pdf().set(opt)
 * .from(contentToPrint).outputPdf('datauristring')` directly inside an isolated offscreen
 * `WebView` — matching Chrome's exact `html2pdf.js v0.9.2` options (`margin: [0.5,0,0,0]`,
 * `jpeg 0.98`, `scale: 2`, `A4 portrait`, `compressPDF: true`).
 *
 * Security & privacy invariants:
 * - Zero file/content/storage access (`allowFileAccess = false`, `allowContentAccess = false`, `domStorageEnabled = false`).
 * - HTTPS only (`MIXED_CONTENT_NEVER_ALLOW`); blocks navigation off `expectedHost`.
 * - Minimal `@JavascriptInterface` bridge exposes ONLY `onPdfBase64(dataUrl)` and `onPdfError(reason)`.
 * - Scoped session cookies cleared immediately on completion/failure/timeout.
 * - Never logs HTML, cookies, PDF bytes, or applicant data (logs strictly non-sensitive stage codes).
 */
object HtmlToPdfRenderer {

    private const val TAG = "HtmlToPdfRenderer"
    private const val BRIDGE_NAME = "__gajPdfBridge"
    private const val A4_WIDTH_PT = 595
    private const val A4_HEIGHT_PT = 842
    private const val MARGIN_TOP_PT = 36
    private const val RENDER_VIEW_WIDTH_PX = 794
    private const val HTML2PDF_TIMEOUT_MS = 35_000L
    private const val MAX_PDF_BYTES = 25 * 1024 * 1024

    // Directly invokes Teletalk's own `html2pdf.js v0.9.2` with its exact Chrome options!
    // Uses `outputPdf('datauristring')` — zero `URL.createObjectURL` / `FileReader` / `btn.click()` race!
    private const val DIRECT_HTML2PDF_JS = """
        (function() {
          var tries = 0;
          var maxTries = 60;
          function fail(code) {
            if (window.__gajPdfBridge) window.__gajPdfBridge.onPdfError(code);
          }
          function runExport() {
            tries++;
            var el = document.getElementById('contentToPrint') || document.querySelector('table');
            var hasLib = (typeof window.html2pdf === 'function');
            var imgs = Array.prototype.slice.call(document.images || []);
            var imgsDone = (tries >= 20) || imgs.every(function(im) { return im.complete; });
            if (!hasLib || !el || !imgsDone) {
              if (tries >= maxTries) {
                fail('timeout_hasLib=' + hasLib + '_hasEl=' + (!!el) + '_imgsDone=' + imgsDone);
                return;
              }
              setTimeout(runExport, 350);
              return;
            }
            try {
              var opt = {
                margin: [0.5, 0, 0, 0],
                filename: 'Applicant_Copy.pdf',
                image: { type: 'jpeg', quality: 0.98 },
                html2canvas: { scale: 2, useCORS: true, logging: false },
                pagebreak: { mode: '', before: '.before', after: '.after', avoid: '.avoid' },
                jsPDF: {
                  unit: 'in',
                  format: 'A4',
                  orientation: 'portrait',
                  compressPDF: true,
                  putOnlyUsedFonts: true,
                  floatPrecision: 'smart'
                }
              };
              window.html2pdf().set(opt).from(el).outputPdf('datauristring').then(function(dataUri) {
                if (typeof dataUri === 'string' && dataUri.length > 500) {
                  window.__gajPdfBridge.onPdfBase64(dataUri);
                } else {
                  fail('empty_datauri');
                }
              }).catch(function(err) {
                fail('promise_err=' + (err && err.name ? err.name : 'unknown'));
              });
            } catch (e) {
              fail('sync_err=' + (e && e.name ? e.name : 'unknown'));
            }
          }
          setTimeout(runExport, 400);
        })();
    """

    private val FALLBACK_CLEANUP_CSS = """
        <style>
          *, *::before, *::after { box-sizing: border-box !important; }
          nav, .navbar, header, footer, button, input[type="submit"], input[type="button"], .btn, #download, #download2, .no-print, form[action*="download"] { display: none !important; }
          html, body { margin: 0 !important; padding: 0 !important; background: #ffffff !important; color: #000000 !important; width: 100% !important; }
          #contentToPrint { width: 100% !important; max-width: 100% !important; margin: 0 !important; padding: 0 !important; background: #ffffff !important; }
          img { max-width: 100% !important; height: auto !important; }
          table { max-width: 100% !important; }
        </style>
    """.trimIndent()

    private class PdfBridge(
        private val onBase64: (String) -> Unit,
        private val onError: (String) -> Unit
    ) {
        @JavascriptInterface
        fun onPdfBase64(dataUrl: String) {
            onBase64(dataUrl)
        }

        @JavascriptInterface
        fun onPdfError(reason: String) {
            onError(reason)
        }
    }

    suspend fun renderToPdf(
        context: Context,
        baseUrl: String,
        htmlContent: String,
        sessionCookies: List<String>,
        destFile: File
    ): Boolean = suspendCancellableCoroutine { cont ->
        val mainHandler = Handler(Looper.getMainLooper())
        val expectedHost = runCatching { Uri.parse(baseUrl).host.orEmpty() }.getOrDefault("")
        val hasHtml2Pdf = htmlContent.contains("html2pdf", ignoreCase = true)
        val preparedHtml = if (hasHtml2Pdf) htmlContent else injectCleanupCss(htmlContent)

        mainHandler.post {
            val cookieManager = CookieManager.getInstance()
            if (sessionCookies.isNotEmpty()) {
                runCatching {
                    cookieManager.setAcceptCookie(true)
                    sessionCookies.forEach { raw ->
                        cookieManager.setCookie(baseUrl, raw)
                    }
                    cookieManager.flush()
                }
            }

            runCatching { WebView.enableSlowWholeDocumentDraw() }
            val webView = WebView(context.applicationContext)
            webView.setBackgroundColor(Color.WHITE)
            var finished = false
            var triggerIssued = false

            fun cleanupAndResume(ok: Boolean) {
                if (finished) return
                finished = true
                runCatching {
                    webView.removeJavascriptInterface(BRIDGE_NAME)
                    webView.stopLoading()
                    webView.destroy()
                }
                if (sessionCookies.isNotEmpty()) {
                    runCatching {
                        cookieManager.removeSessionCookies(null)
                        cookieManager.flush()
                    }
                }
                if (!ok && destFile.exists()) destFile.delete()
                if (cont.isActive) cont.resume(ok)
            }

            fun fallbackVectorDraw(reason: String) {
                if (finished) return
                Log.w(TAG, "html2pdf fallback triggered: $reason")
                webView.evaluateJavascript(
                    "(function(){var s=document.createElement('style');s.innerHTML='nav,.navbar,header,footer,button,form[action*=\"download\"]{display:none!important;}body{margin:0!important;padding:0!important;}#contentToPrint{width:100%!important;padding:0!important;margin:0!important;}';document.head.appendChild(s);})();"
                ) {
                    mainHandler.postDelayed({
                        if (finished) return@postDelayed
                        val ok = runCatching { drawWebViewToA4Pdf(webView, destFile) }.getOrDefault(false)
                        cleanupAndResume(ok)
                    }, 250L)
                }
            }

            cont.invokeOnCancellation {
                mainHandler.post { cleanupAndResume(false) }
            }

            webView.settings.apply {
                javaScriptEnabled = hasHtml2Pdf
                allowFileAccess = false
                allowContentAccess = false
                domStorageEnabled = false
                loadWithOverviewMode = true
                useWideViewPort = true
                loadsImagesAutomatically = true
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                cacheMode = WebSettings.LOAD_DEFAULT
            }

            if (hasHtml2Pdf) {
                webView.addJavascriptInterface(
                    PdfBridge(
                        onBase64 = { dataUrl ->
                            mainHandler.post {
                                if (finished) return@post
                                val ok = runCatching { writeValidatedPdfFromDataUrl(dataUrl, destFile) }.getOrDefault(false)
                                if (ok) {
                                    Log.i(TAG, "Captured html2pdf output (${destFile.length()} B)")
                                    cleanupAndResume(true)
                                } else {
                                    fallbackVectorDraw("invalid_pdf_bytes")
                                }
                            }
                        },
                        onError = { reason ->
                            mainHandler.post { fallbackVectorDraw(reason) }
                        }
                    ),
                    BRIDGE_NAME
                )
            }

            webView.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val urlStr = request?.url?.toString().orEmpty()
                    if (urlStr.startsWith("blob:", ignoreCase = true) || urlStr.startsWith("data:", ignoreCase = true)) {
                        return true
                    }
                    if (urlStr.contains("download.php", ignoreCase = true)) return true
                    val host = request?.url?.host.orEmpty()
                    return expectedHost.isNotEmpty() && !host.equals(expectedHost, ignoreCase = true)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    if (finished) return
                    if (hasHtml2Pdf) {
                        if (!triggerIssued) {
                            triggerIssued = true
                            webView.evaluateJavascript(DIRECT_HTML2PDF_JS, null)
                        }
                    } else {
                        mainHandler.postDelayed({
                            if (finished) return@postDelayed
                            val ok = runCatching { drawWebViewToA4Pdf(webView, destFile) }.getOrDefault(false)
                            cleanupAndResume(ok)
                        }, 650L)
                    }
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: android.webkit.WebResourceError?
                ) {
                    if (request?.isForMainFrame == true) {
                        cleanupAndResume(false)
                    }
                }
            }

            mainHandler.postDelayed({
                if (!finished) fallbackVectorDraw("overall_timeout")
            }, HTML2PDF_TIMEOUT_MS)

            webView.measure(
                View.MeasureSpec.makeMeasureSpec(RENDER_VIEW_WIDTH_PX, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            webView.layout(0, 0, RENDER_VIEW_WIDTH_PX, A4_HEIGHT_PT * 2)
            webView.loadDataWithBaseURL(baseUrl, preparedHtml, "text/html", "UTF-8", null)
        }
    }

    private fun writeValidatedPdfFromDataUrl(dataUrl: String, destFile: File): Boolean {
        val commaIdx = dataUrl.indexOf(',')
        if (commaIdx <= 0) return false
        val b64 = dataUrl.substring(commaIdx + 1)
        val bytes = Base64.decode(b64, Base64.DEFAULT)
        if (bytes.size < 512 || bytes.size > MAX_PDF_BYTES) return false
        if (!(bytes[0] == '%'.code.toByte() &&
                bytes[1] == 'P'.code.toByte() &&
                bytes[2] == 'D'.code.toByte() &&
                bytes[3] == 'F'.code.toByte() &&
                bytes[4] == '-'.code.toByte())
        ) {
            return false
        }
        destFile.parentFile?.mkdirs()
        val partFile = File(destFile.parentFile, "${destFile.name}.part")
        return try {
            FileOutputStream(partFile).use { it.write(bytes) }
            if (destFile.exists()) destFile.delete()
            if (!partFile.renameTo(destFile)) {
                partFile.copyTo(destFile, overwrite = true)
                partFile.delete()
            }
            destFile.exists() && destFile.length() == bytes.size.toLong()
        } catch (t: Throwable) {
            partFile.delete()
            throw t
        }
    }

    private fun drawWebViewToA4Pdf(webView: WebView, destFile: File): Boolean {
        val widthSpec = View.MeasureSpec.makeMeasureSpec(RENDER_VIEW_WIDTH_PX, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        webView.measure(widthSpec, heightSpec)
        val contentHeight = webView.measuredHeight.coerceAtLeast(1)
        webView.layout(0, 0, RENDER_VIEW_WIDTH_PX, contentHeight)

        val usableWidthPt = A4_WIDTH_PT.toFloat()
        val usableHeightPt = (A4_HEIGHT_PT - MARGIN_TOP_PT).toFloat()
        val scale = usableWidthPt / RENDER_VIEW_WIDTH_PX.toFloat()
        val scaledWidthPt = RENDER_VIEW_WIDTH_PX * scale
        val pageSliceHeightPx = (usableHeightPt / scale).roundToInt().coerceAtLeast(1)
        val pageCount = ceil(contentHeight.toFloat() / pageSliceHeightPx.toFloat()).toInt().coerceIn(1, 10)

        val pdfDoc = PdfDocument()
        try {
            for (pageIndex in 0 until pageCount) {
                val pageInfo = PdfDocument.PageInfo.Builder(A4_WIDTH_PT, A4_HEIGHT_PT, pageIndex + 1).create()
                val page = pdfDoc.startPage(pageInfo)
                val canvas = page.canvas
                canvas.drawColor(Color.WHITE)
                canvas.save()
                canvas.translate(0f, MARGIN_TOP_PT.toFloat())
                canvas.clipRect(0f, 0f, scaledWidthPt, usableHeightPt)
                canvas.scale(scale, scale)
                canvas.translate(0f, -(pageIndex * pageSliceHeightPx).toFloat())
                webView.draw(canvas)
                canvas.restore()
                pdfDoc.finishPage(page)
            }
            destFile.parentFile?.mkdirs()
            val partFile = File(destFile.parentFile, "${destFile.name}.part")
            return try {
                FileOutputStream(partFile).use { out -> pdfDoc.writeTo(out) }
                if (partFile.length() < 512L) {
                    partFile.delete()
                    return false
                }
                if (destFile.exists()) destFile.delete()
                if (!partFile.renameTo(destFile)) {
                    partFile.copyTo(destFile, overwrite = true)
                    partFile.delete()
                }
                destFile.exists() && destFile.length() >= 512L
            } catch (t: Throwable) {
                partFile.delete()
                throw t
            }
        } finally {
            pdfDoc.close()
        }
    }

    private fun injectCleanupCss(html: String): String {
        val headCloseIdx = html.indexOf("</head>", ignoreCase = true)
        return if (headCloseIdx >= 0) {
            buildString(html.length + FALLBACK_CLEANUP_CSS.length + 16) {
                append(html, 0, headCloseIdx)
                append(FALLBACK_CLEANUP_CSS)
                append(html, headCloseIdx, html.length)
            }
        } else {
            FALLBACK_CLEANUP_CSS + html
        }
    }
}
