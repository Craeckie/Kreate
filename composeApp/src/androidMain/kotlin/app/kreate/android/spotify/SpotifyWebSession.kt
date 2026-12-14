package app.kreate.android.spotify

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.knighthat.innertube.UserAgents
import java.net.URLEncoder

/**
 * What a logged-out visit to open.spotify.com yields: the web player's anonymous bearer token
 * and, if the page searched, the current `searchTracks` persisted-query hash.
 */
data class SpotifySession( val bearer: String, val searchHash: String?, val obtainedAtMs: Long )

/**
 * Loads open.spotify.com's search page in a hidden, never-attached [WebView] and reads the
 * `authorization` header and `searchTracks` body of the page's own requests. Nothing is
 * computed here: the page fetches its token itself, so Spotify's token TOTP never has to be
 * reimplemented. No login is involved; the token is the one any logged-out visitor gets.
 */
object SpotifyWebSession {

    private val logger = Logger.withTag( "SpotifyWebSession" )
    private const val BRIDGE = "KreateSpotifyBridge"
    private const val TIMEOUT_MS = 30_000L
    /** How long to keep waiting for the search hash once the token is in. */
    private const val HASH_GRACE_MS = 6_000L

    /**
     * Wraps `fetch` and `XMLHttpRequest` before the page's own scripts run and reports the
     * bearer and the `searchTracks` hash to [BRIDGE]. Kept free of newer syntax so that old
     * WebView versions parse it.
     */
    val CAPTURE_SCRIPT = """
        (function () {
          if (window.__kreateSpotifyHook) return;
          window.__kreateSpotifyHook = true;
          function bridge() { return window.$BRIDGE; }
          function report(auth, body) {
            var b = bridge();
            if (!b) return;
            try {
              if (auth && /^Bearer /i.test(auth)) b.onBearer(auth.replace(/^Bearer\s+/i, ''));
              if (body && typeof body === 'string' && body.indexOf('searchTracks') >= 0) {
                var m = JSON.parse(body);
                var h = m && m.extensions && m.extensions.persistedQuery && m.extensions.persistedQuery.sha256Hash;
                if (h) b.onSearchHash(h);
              }
            } catch (e) {}
          }
          function headerOf(h) {
            if (!h) return null;
            try {
              if (typeof h.get === 'function') return h.get('authorization');
              for (var k in h) if (k.toLowerCase() === 'authorization') return h[k];
            } catch (e) {}
            return null;
          }
          var origFetch = window.fetch;
          if (origFetch) window.fetch = function (input, init) {
            try {
              var auth = headerOf(init && init.headers) || (input && input.headers ? headerOf(input.headers) : null);
              report(auth, init && init.body);
            } catch (e) {}
            return origFetch.apply(this, arguments);
          };
          var origSet = XMLHttpRequest.prototype.setRequestHeader;
          XMLHttpRequest.prototype.setRequestHeader = function (k, v) {
            try { if (String(k).toLowerCase() === 'authorization') report(v, null); } catch (e) {}
            return origSet.apply(this, arguments);
          };
          var origSend = XMLHttpRequest.prototype.send;
          XMLHttpRequest.prototype.send = function (body) {
            try { report(null, body); } catch (e) {}
            return origSend.apply(this, arguments);
          };
        })();
    """.trimIndent()

    private class Bridge {
        val bearer = CompletableDeferred<String>()
        val searchHash = CompletableDeferred<String>()

        @JavascriptInterface
        fun onBearer( token: String ) { bearer.complete( token ) }

        @JavascriptInterface
        fun onSearchHash( hash: String ) { searchHash.complete( hash ) }
    }

    /**
     * Opens the search page for [searchTerm] and waits for the page's token (and, briefly, its
     * search hash). Returns null if no token showed up in time.
     */
    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    suspend fun capture( context: Context, searchTerm: String ): SpotifySession? = withContext( Dispatchers.Main ) {
        val bridge = Bridge()
        val webView = WebView( context.applicationContext )
        try {
            webView.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                userAgentString = UserAgents.CHROME_WINDOWS
                blockNetworkImage = true
                mediaPlaybackRequiresUserGesture = true
            }
            webView.addJavascriptInterface( bridge, BRIDGE )

            val documentStart = WebViewFeature.isFeatureSupported( WebViewFeature.DOCUMENT_START_SCRIPT )
            if( documentStart )
                WebViewCompat.addDocumentStartJavaScript( webView, CAPTURE_SCRIPT, setOf( "https://open.spotify.com" ) )

            webView.webViewClient = object : WebViewClient() {
                // Fallback for WebViews without document-start scripts: request headers of
                // fetch/XHR calls are visible here (bodies are not, so no search hash then).
                override fun shouldInterceptRequest( view: WebView?, request: WebResourceRequest? ): WebResourceResponse? {
                    val auth = request?.requestHeaders?.entries
                        ?.firstOrNull { it.key.equals( "authorization", ignoreCase = true ) }
                        ?.value
                    if( auth != null && auth.startsWith( "Bearer ", ignoreCase = true )
                        && request.url.host?.endsWith( "spotify.com" ) == true )
                        bridge.onBearer( auth.substring( 7 ).trim() )
                    return null
                }

                override fun onPageStarted( view: WebView?, url: String?, favicon: android.graphics.Bitmap? ) {
                    if( !documentStart ) view?.evaluateJavascript( CAPTURE_SCRIPT, null )
                }
            }

            val term = URLEncoder.encode( searchTerm, "UTF-8" ).replace( "+", "%20" )
            webView.loadUrl( "https://open.spotify.com/search/$term/tracks" )

            val bearer = withTimeoutOrNull( TIMEOUT_MS ) { bridge.bearer.await() }
            if( bearer == null ) {
                logger.w { "No web-player token within ${TIMEOUT_MS / 1000}s" }
                return@withContext null
            }
            val hash = withTimeoutOrNull( HASH_GRACE_MS ) { bridge.searchHash.await() }
            logger.i { "Got anonymous web-player token; search hash ${if( hash != null ) "captured" else "not seen"}" }
            SpotifySession( bearer, hash, System.currentTimeMillis() )
        } finally {
            webView.stopLoading()
            webView.removeJavascriptInterface( BRIDGE )
            webView.destroy()
        }
    }
}
