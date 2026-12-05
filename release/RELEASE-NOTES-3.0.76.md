# StepDaddy Gateway 3.0.76

Faster TiviMate channel changes on ONN sticks, plus a loopback health proxy bypass.

- **ONN zap latency** — memory-lite sticks now run a staggered lite stream prewarm (was skipped). After a successful resolve, neighbors ±1/±2 are warmed and the first `/vod-content` segment tip is prefetched.
- Soft-serve window extended to **20s** so nearby channel changes keep last-good manifests during CDN refresh.
- Loopback health probes force `Proxy.NO_PROXY` so a broken system HTTP proxy cannot show Offline / HTTP 501 while the gateway is healthy.
- Turnstile/playlist-token handshake is **not** in this build (still latent for cold CDN token 403s); ship separately when ready.

Validation: unit tests (prewarm + soft-serve TTL); signed release APK; install verify on ONN `/health` + stream probes.

Install the release APK over the existing release installation. User data is retained.
