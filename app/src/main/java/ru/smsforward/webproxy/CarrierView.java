package ru.smsforward.webproxy;

import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Handler;
import android.webkit.CookieManager;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.SslErrorHandler;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.webkit.JavaScriptReplyProxy;
import androidx.webkit.WebMessageCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import org.drinkless.tdlib.TdApi;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

public final class CarrierView {
    private static final String NATIVE_BRIDGE = "AndroidTelegramWebProxy";
    private static final int MAX_FRAME = 1_048_584;
    private static final String SCRIPT = """
        (() => {
          if (window !== window.top) return;
          const native = window.AndroidTelegramWebProxy;
          let receive;
          const bridge = Object.freeze(Object.defineProperties({}, {
            postMessage: {value(value) {
              if (ArrayBuffer.isView(value)) {
                value = value.buffer.slice(value.byteOffset, value.byteOffset + value.byteLength);
              }
              if (typeof value === 'string' || value instanceof ArrayBuffer) native.postMessage(value);
            }},
            onmessage: {get() { return receive; }, set(value) { receive = value; }}
          }));
          native.onmessage = event => {
            if (typeof receive === 'function') receive.call(bridge, {data: event.data});
          };
          Object.defineProperty(window, %s, {value: bridge});
          for (const name of ['localStorage', 'sessionStorage', 'indexedDB', 'caches',
              'Worker', 'SharedWorker', 'BroadcastChannel', 'open', 'RTCPeerConnection',
              'WebTransport', 'webkitRTCPeerConnection']) {
            Object.defineProperty(window, name, {value: undefined});
          }
          Object.defineProperty(Navigator.prototype, 'serviceWorker', {value: undefined});
          const addPolicy = () => {
            const policy = document.createElement('meta');
            policy.httpEquiv = 'Content-Security-Policy';
            policy.content = %s;
            document.documentElement.prepend(policy);
          };
          if (document.documentElement) addPolicy();
          else new MutationObserver((items, observer) => {
            if (document.documentElement) {
              observer.disconnect();
              addPolicy();
            }
          }).observe(document, {childList: true});
        })();
        """;

    private final WebView view;
    private final Handler handler;
    private final TdApi.WebProxyCarrier carrier;
    private final Uri origin;
    private final Consumer<TdApi.WebProxyCarrierMessage> onMessage;
    private final BiConsumer<TdApi.WebProxyCarrierError, String> onError;
    private final Runnable onPageLoaded;
    private JavaScriptReplyProxy reply;
    private boolean closed;
    private boolean destroyed;

    public static boolean supported() {
        return WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
            && WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_ARRAY_BUFFER)
            && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT);
    }

    public CarrierView(Context context, Handler handler, TdApi.WebProxyCarrier carrier, ProxyInput proxy,
                Consumer<TdApi.WebProxyCarrierMessage> onMessage,
                BiConsumer<TdApi.WebProxyCarrierError, String> onError,
                Runnable onPageLoaded) {
        this.handler = handler;
        this.carrier = carrier;
        this.onMessage = onMessage;
        this.onError = onError;
        this.onPageLoaded = onPageLoaded;
        origin = Uri.parse(carrier.origin);
        if (!sameOrigin(Uri.parse("https://" + proxy.host)) || !allowed(Uri.parse(carrier.url))
            || !"TelegramWebProxy".equals(carrier.bridgeObjectName)
            || !Objects.equals(carrier.pathPrefix, proxy.path.isEmpty() ? "/" : "/" + proxy.path + "/")) {
            throw new IllegalArgumentException("Invalid carrier origin");
        }

        view = new WebView(context);
        try {
            configure();
        } catch (RuntimeException error) {
            destroy();
            throw error;
        }
    }

    private void configure() {
        WebView.setWebContentsDebuggingEnabled(false);
        CookieManager.getInstance().setAcceptCookie(false);
        WebSettings settings = view.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(false);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setSupportMultipleWindows(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
        settings.setLoadsImagesAutomatically(false);
        settings.setGeolocationEnabled(false);
        settings.setMediaPlaybackRequiresUserGesture(true);
        view.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(android.webkit.ConsoleMessage message) {
                return true;
            }
        });
        view.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView webView, WebResourceRequest request) {
                if (!request.isForMainFrame()) return true;
                if (!carrier.url.equals(request.getUrl().toString())) {
                    fail(new TdApi.WebProxyCarrierErrorLoadFailed("Unexpected navigation"),
                        "WEB-прокси перенаправил страницу на другой адрес.");
                    return true;
                }
                return false;
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView webView, WebResourceRequest request) {
                if (allowed(request.getUrl())) return null;
                return new WebResourceResponse("text/plain", "UTF-8", new ByteArrayInputStream(new byte[0]));
            }

            @Override
            public void onPageStarted(WebView webView, String url, Bitmap icon) {
                if (!carrier.url.equals(url)) {
                    fail(new TdApi.WebProxyCarrierErrorLoadFailed("Unexpected navigation"),
                        "WEB-прокси перенаправил страницу на другой адрес.");
                }
            }

            @Override
            public void onPageFinished(WebView webView, String url) {
                if (!closed && allowed(Uri.parse(url))) onPageLoaded.run();
            }

            @Override
            public void onReceivedError(WebView webView, WebResourceRequest request, WebResourceError error) {
                if (request.isForMainFrame()) fail(
                    new TdApi.WebProxyCarrierErrorLoadFailed("Network or web view error"),
                    "WebView не загрузил страницу прокси. Ошибка " + error.getErrorCode() + ".");
            }

            @Override
            public void onReceivedHttpError(WebView webView, WebResourceRequest request, WebResourceResponse error) {
                if (request.isForMainFrame()) fail(
                    new TdApi.WebProxyCarrierErrorLoadFailed("HTTP error"),
                    "Сервер WEB-прокси вернул HTTP " + error.getStatusCode() + ".");
            }

            @Override
            public void onReceivedSslError(WebView webView, SslErrorHandler handler, SslError error) {
                handler.cancel();
                fail(new TdApi.WebProxyCarrierErrorLoadFailed("Invalid TLS certificate"),
                    "WebView отклонил сертификат WEB-прокси.");
            }

            @Override
            public boolean onRenderProcessGone(WebView webView, RenderProcessGoneDetail detail) {
                fail(new TdApi.WebProxyCarrierErrorTerminated(), "Android остановил процесс WebView.");
                destroy();
                return true;
            }
        });

        String scope = "https://" + origin.getHost();
        var allowedOrigin = java.util.Collections.singleton(scope);
        WebViewCompat.addWebMessageListener(view, NATIVE_BRIDGE, allowedOrigin, (webView, message, source, mainFrame, peer) -> {
            if (closed || !mainFrame || !sameOrigin(source)) return;
            if (message.getType() == WebMessageCompat.TYPE_ARRAY_BUFFER) {
                byte[] data = message.getArrayBuffer();
                if (data.length > MAX_FRAME) {
                    fail(new TdApi.WebProxyCarrierErrorTerminated(), "WEB-прокси прислал слишком большой кадр.");
                    return;
                }
                reply = peer;
                onMessage.accept(new TdApi.WebProxyCarrierMessageBinary(data));
            } else if (message.getType() == WebMessageCompat.TYPE_STRING) {
                String data = message.getData();
                if (data != null && data.length() <= 4096) {
                    reply = peer;
                    onMessage.accept(new TdApi.WebProxyCarrierMessageText(data));
                }
            }
        });
        String policy = "default-src 'none'; script-src 'unsafe-inline'; connect-src " + scope
            + " wss://" + origin.getHost() + "; base-uri 'none'; form-action 'none'; frame-src 'none'; worker-src 'none'";
        WebViewCompat.addDocumentStartJavaScript(view, String.format(java.util.Locale.ROOT, SCRIPT,
            JSONObject.quote(carrier.bridgeObjectName), JSONObject.quote(policy)), allowedOrigin);
    }

    public void start() {
        view.loadUrl(carrier.url);
    }

    public void send(byte[] data) {
        if (closed) return;
        if (reply == null) {
            fail(new TdApi.WebProxyCarrierErrorTerminated(), "Страница WEB-прокси не открыла канал обмена данными.");
            return;
        }
        try {
            reply.postMessage(data);
        } catch (RuntimeException ignored) {
            fail(new TdApi.WebProxyCarrierErrorTerminated(), "Не удалось передать данные в WebView.");
        }
    }

    public void close() {
        if (closed) return;
        closed = true;
        if (reply == null) {
            destroy();
            return;
        }
        try {
            reply.postMessage("{\"t\":\"close\"}");
            handler.postDelayed(this::destroy, 200);
        } catch (RuntimeException ignored) {
            destroy();
        }
    }

    private void fail(TdApi.WebProxyCarrierError error, String message) {
        if (closed) return;
        closed = true;
        onError.accept(error, message);
        handler.post(this::destroy);
    }

    private void destroy() {
        if (destroyed) return;
        destroyed = true;
        view.stopLoading();
        view.destroy();
    }

    private boolean sameOrigin(Uri uri) {
        return "https".equals(uri.getScheme()) && "https".equals(origin.getScheme())
            && uri.getUserInfo() == null && origin.getUserInfo() == null
            && (uri.getPort() == -1 || uri.getPort() == 443)
            && (origin.getPort() == -1 || origin.getPort() == 443)
            && uri.getHost() != null && uri.getHost().equalsIgnoreCase(origin.getHost());
    }

    private boolean allowed(Uri uri) {
        String path = uri.getEncodedPath();
        if (!sameOrigin(uri) || path == null || !path.startsWith(carrier.pathPrefix)) return false;
        for (String segment : uri.getPathSegments()) {
            if (".".equals(segment) || "..".equals(segment) || segment.indexOf('/') >= 0
                || segment.indexOf('\\') >= 0 || segment.indexOf('%') >= 0) return false;
        }
        return true;
    }
}
