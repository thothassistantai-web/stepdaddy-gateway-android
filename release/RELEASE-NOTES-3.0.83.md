# StepDaddy Gateway 3.0.83

versionCode: 30083

## Highlights

- **No "Appear on top" prompt** — the gateway no longer opens Android's overlay-permission settings page on launch, so it never covers TiviMate when `SYSTEM_ALERT_WINDOW` is denied.
- **No-overlay Turnstile seam (from 3.0.82)** — `UnavailableTurnstileTicketProvider` is the default; no draw-over dembed WebView ships, so the "This player only works when embedded" page cannot appear.
- **DDL healer (from 3.0.82)** — hub release, Turnstile limiter, TURNSTILE_TIMEOUT vs BUSY classification.
- **Post-upgrade runtime-tune refresh (from 3.0.82)** — synced versionCode is marked only after a successful refresh.

## Validation

- S21 (SM-G998U) sideload of 3.0.83-debug: `/health` ok on 3.0.83-debug, 899 channels, EPG ready.
- TiviMate live picture on channel 690, no embed text, overlay appop deny, Appear-on-top page not shown.

## OTA / fleet

- Runtime-tune unchanged (v17).
- OTA manifest **30083**.
