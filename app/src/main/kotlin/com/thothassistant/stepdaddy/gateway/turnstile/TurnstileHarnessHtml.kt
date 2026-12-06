package com.thothassistant.stepdaddy.gateway.turnstile

import com.thothassistant.stepdaddy.gateway.upstream.DembedChallenge
import org.json.JSONObject

/**
 * Minimal off-screen page that renders only the Cloudflare Turnstile widget (never the
 * dembed player page itself) and, when [Redeem] is supplied, POSTs the dembed page-ticket
 * redeem from inside the same browser context so the WebView's own cookies/UA are used.
 *
 * Loaded with `loadDataWithBaseURL(pageUrl, …)` so the document origin is the dembed origin.
 */
object TurnstileHarnessHtml {
    const val JS_BRIDGE = "StepDaddyTs"
    /**
     * dembed's daddy.min.js renders with `action: "watch"`; the redeem endpoint verifies the
     * action, so a token minted without it is answered `403 {"ticket":""}`.
     */
    const val DEMBED_ACTION = "watch"
    private const val API_JS = "https://challenges.cloudflare.com/turnstile/v0/api.js?render=explicit&onload=__sdOnload"

    data class Redeem(val challenge: DembedChallenge, val proof: String)

    fun build(siteKey: String, pageUrl: String, redeem: Redeem?): String {
        val cfg = JSONObject()
            .put("sitekey", siteKey)
            .put("pageUrl", pageUrl)
            .put("action", DEMBED_ACTION)
        if (redeem != null) {
            cfg.put(
                "redeem",
                JSONObject()
                    .put("n", redeem.challenge.n)
                    .put("e", redeem.challenge.e.toString())
                    .put("m", redeem.challenge.m)
                    .put("p", redeem.proof),
            )
        }
        // JSON is embedded in a <script>; escape "</" so values can never close the tag.
        val cfgJs = cfg.toString().replace("</", "<\\/")
        return """
<!doctype html>
<html><head>
<meta name="viewport" content="width=device-width,initial-scale=1">
<script>
var SD = $cfgJs;
function sdReport(fn, a, b, c) {
  try { $JS_BRIDGE[fn](a, b === undefined ? "" : b, c === undefined ? "" : c); } catch (e) {}
}
function sdOnToken(t) {
  if (!SD.redeem) { sdReport("onToken", t); return; }
  var body = new URLSearchParams();
  body.set("redeem", "1");
  body.set("n", SD.redeem.n);
  body.set("e", SD.redeem.e);
  body.set("m", SD.redeem.m);
  body.set("p", SD.redeem.p);
  body.set("cf-turnstile-response", t);
  fetch(SD.pageUrl, {
    method: "POST",
    body: body,
    credentials: "include",
    cache: "no-store",
    headers: { "Accept": "application/json, text/plain, */*" }
  }).then(function (r) {
    return r.text().then(function (x) { sdReport("onRedeem", String(r.status), x, t); });
  }).catch(function (e) { sdReport("onRedeemError", String(e), t); });
}
window.__sdOnload = function () {
  try {
    turnstile.render("#w", {
      sitekey: SD.sitekey,
      action: SD.action,
      retry: "auto",
      "refresh-expired": "never",
      callback: sdOnToken,
      "error-callback": function (c) { sdReport("onError", "widget_error:" + c); return true; },
      "timeout-callback": function () { sdReport("onError", "widget_timeout"); },
      "expired-callback": function () { sdReport("onError", "widget_expired"); }
    });
  } catch (e) { sdReport("onError", "render:" + e); }
};
</script>
<script src="$API_JS" async defer></script>
</head><body><div id="w"></div></body></html>
""".trimIndent()
    }
}
