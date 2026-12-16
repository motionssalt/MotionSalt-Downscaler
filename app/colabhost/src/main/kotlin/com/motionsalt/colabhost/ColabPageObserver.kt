package com.motionsalt.colabhost

import android.net.Uri
import android.webkit.WebView
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.motionsalt.core.ColabCardAndStatusDetector
import com.motionsalt.core.ColabHostAllowList
import com.motionsalt.core.ColabPageSignal

/**
 * Minimal, audited page observer for Colab and Colab-output origins ONLY.
 * Never injected into Google Sign-In or Account pages.
 * Detects only the MotionSalt connection card and known Colab GPU/disconnect status banners.
 */
object ColabPageObserver {
    private const val LISTENER_NAME = "msuColabHost"

    private val DEFAULT_ORIGIN_RULES = setOf(
        "https://colab.research.google.com",
        "https://colab.google",
        "https://*.colab.research.google.com",
        "https://*.googleusercontent.com",
    )

    // Minimal audited DOM observer: reads only .msd-card connection code/state and short Colab dialog/toolbar text.
    // No keylogging, no form scraping, no credential reading.
    private val OBSERVER_JS = """
        (function() {
          if (window.__msuObserverInstalled) return;
          window.__msuObserverInstalled = true;
          var lastPairing = "";
          var lastStopped = false;
          var lastStatus = "";
          var timer = null;

          function post(obj) {
            try {
              if (window.$LISTENER_NAME && typeof window.$LISTENER_NAME.postMessage === "function") {
                window.$LISTENER_NAME.postMessage(JSON.stringify(obj));
              }
            } catch (_) {}
          }

          function scan() {
            try {
              var card = document.querySelector('.msd-card[data-state="connected"]');
              if (card) {
                var input = card.querySelector('input[aria-label="Connection code"]');
                var link = card.querySelector('a[href*="connect"]');
                var raw = (input && input.value) || (link && link.getAttribute("href")) || "";
                if (raw && raw !== lastPairing) {
                  lastPairing = raw;
                  post({ type: "pairing", code: raw });
                }
              }
              var stopped = document.querySelector('.msd-card[data-state="stopped"]');
              if (stopped && !lastStopped) {
                lastStopped = true;
                post({ type: "stopped" });
              }
              var parts = [];
              var nodes = document.querySelectorAll('[role="dialog"], md-dialog, paper-dialog, colab-status-bar, .msd-note');
              for (var i = 0; i < nodes.length && i < 8; i++) {
                var txt = (nodes[i].innerText || nodes[i].textContent || "").trim();
                if (txt) parts.push(txt.slice(0, 220));
              }
              var reconnectBtn = document.querySelector('.reconnect-button, #connect');
              var reconnectVisible = false;
              if (reconnectBtn) {
                var btnText = (reconnectBtn.innerText || reconnectBtn.textContent || "").toLowerCase();
                if (btnText.indexOf("reconnect") >= 0) {
                  reconnectVisible = true;
                }
              }
              var joined = parts.join(" | ").slice(0, 500);
              var statusKey = joined + "::" + reconnectVisible;
              if ((joined.length > 0 || reconnectVisible) && statusKey !== lastStatus) {
                lastStatus = statusKey;
                post({ type: "status", text: joined, reconnectVisible: reconnectVisible });
              }
            } catch (_) {}
          }

          function schedule() {
            if (timer) return;
            timer = setTimeout(function() {
              timer = null;
              scan();
            }, 350);
          }

          if (document.readyState === "loading") {
            document.addEventListener("DOMContentLoaded", scan, { once: true });
          } else {
            scan();
          }

          try {
            var mo = new MutationObserver(schedule);
            mo.observe(document.documentElement || document, { childList: true, subtree: true });
          } catch (_) {}

          setInterval(scan, 2500);
        })();
    """.trimIndent()

    fun install(
        webView: WebView,
        extraAllowedOrigins: Set<String> = emptySet(),
        onSignals: (List<ColabPageSignal>) -> Unit,
    ) {
        val originRules = DEFAULT_ORIGIN_RULES + extraAllowedOrigins
        val listenerSupported = runCatching {
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
        }.getOrDefault(false)
        val docStartSupported = runCatching {
            WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        }.getOrDefault(false)

        if (listenerSupported) {
            runCatching {
                WebViewCompat.addWebMessageListener(
                    webView,
                    LISTENER_NAME,
                    originRules,
                    object : WebViewCompat.WebMessageListener {
                        override fun onPostMessage(
                            view: WebView,
                            message: WebMessageCompat,
                            sourceOrigin: Uri,
                            isMainFrame: Boolean,
                            replyProxy: androidx.webkit.JavaScriptReplyProxy,
                        ) {
                            val data = message.data ?: return
                            val signals = ColabCardAndStatusDetector.parseObserverMessage(data)
                            if (signals.isNotEmpty()) {
                                onSignals(signals)
                            }
                        }
                    },
                )
            }
        }

        if (docStartSupported) {
            runCatching {
                WebViewCompat.addDocumentStartJavaScript(webView, OBSERVER_JS, originRules)
            }
        }
    }

    fun uninstall(webView: WebView) {
        val listenerSupported = runCatching {
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
        }.getOrDefault(false)
        if (listenerSupported) {
            runCatching { WebViewCompat.removeWebMessageListener(webView, LISTENER_NAME) }
        }
    }

    fun runFallbackScanIfAllowed(
        webView: WebView,
        currentUrl: String,
        allowList: ColabHostAllowList,
        onSignals: (List<ColabPageSignal>) -> Unit,
    ) {
        if (!allowList.isObserverAllowedOrigin(currentUrl)) return
        val fallbackJs = """
            (function() {
              try {
                var card = document.querySelector('.msd-card[data-state="connected"]');
                if (card) {
                  var input = card.querySelector('input[aria-label="Connection code"]');
                  var link = card.querySelector('a[href*="connect"]');
                  var raw = (input && input.value) || (link && link.getAttribute("href")) || "";
                  if (raw) return JSON.stringify({ type: "pairing", code: raw });
                }
                var stopped = document.querySelector('.msd-card[data-state="stopped"]');
                if (stopped) return JSON.stringify({ type: "stopped" });
              } catch (_) {}
              return "";
            })();
        """.trimIndent()
        runCatching {
            webView.evaluateJavascript(fallbackJs) { rawResult ->
                if (rawResult.isNullOrBlank() || rawResult == "null" || rawResult == "\"\"") return@evaluateJavascript
                val unquoted = runCatching { org.json.JSONTokener(rawResult).nextValue() as? String }.getOrNull() ?: return@evaluateJavascript
                val signals = ColabCardAndStatusDetector.parseObserverMessage(unquoted)
                if (signals.isNotEmpty()) onSignals(signals)
            }
        }
    }
}
