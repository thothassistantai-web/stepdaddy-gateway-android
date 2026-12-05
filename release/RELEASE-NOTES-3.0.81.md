# StepDaddy Gateway 3.0.81

versionCode: 30081

## Highlights

- **DDL 503/504 healing** — playlist-token HTTP 403 is classified as CDN token refusal (not mirror-dead), so hub/mirror walk continues; longer hub/mirror budgets; ContentRoutes avoids LinkedHashMap negotiation hangs that held proxy slots.
- **Runtime-tune v17** — `mirrorAttemptTimeoutMs` 14s, hedged mirror race off, S21/DDL-oriented proxy/upstream waits (fleet picks up via `main` raw + Releases asset).
- **Domain-relay v6** — prefer live `dlhd.st` / `dlhd.pk` / `thedaddy.pk`; block dead `dlstreams.st` / `dlive.sx`.
- Carries forward 3.0.76–3.0.79 catalog/playback work already in tree (Global Free TV, dulo default-off, ntv.st failover, loopback health proxy bypass, stream prewarm).

## Validation

- Unit tests + signed release/debug APKs.
- S21 sideload: `/health` version match + DDL stream smoke.

## OTA / fleet

- Pair with **runtime-tune v17** on this tag and on `main/release/runtime-tune.json`.
- OTA manifest **30081**.
