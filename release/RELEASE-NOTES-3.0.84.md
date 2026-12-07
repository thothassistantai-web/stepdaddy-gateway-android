# StepDaddy Gateway 3.0.84

versionCode: 30084

## Highlights

- **Turnstile no longer strikes mirrors** — Turnstile failures put only that channel on a 90s cooldown (stale-good or 504); they never count as mirror strikes or trip the global breaker.
- **Unknown channel ids return 404** — invalid ids are rejected before any upstream fetch, so they can't poison mirror health.
- **Global lockout only on real mirror failure** — the outage breaker opens only when every mirror fails; backoff starts at 10s, is capped at 60s, uses one half-open probe, and the first successful stream or canary closes it.
- **Runtime-tune v18** — 20s master/upstream cache, 4 upstream slots, 8s per-mirror attempt, hedged mirror race off (code defaults match).
- **Serial boot warmup** — channels warm one at a time after the server binds and pause while you are watching; the HTTP server restarts itself if its port closes.
- **Headless Turnstile solver** — tokens are solved in a private off-screen VirtualDisplay: no overlay, no `SYSTEM_ALERT_WINDOW`, no visible embed page.

## Known issue

- Intermittent `playlist_token` 403 from upstream; it recovers on retry.

## Validation

- 607 unit tests passed from a clean build.
- S21 (SM-G998U): all 10 test channels returned 200 two minutes after a simulated boot.
- Headless solver obtains Turnstile tokens with no overlay while `SYSTEM_ALERT_WINDOW` is denied.

## OTA / fleet

- Runtime-tune **v18** (raw `main` + release asset).
- OTA manifest **30084**.
