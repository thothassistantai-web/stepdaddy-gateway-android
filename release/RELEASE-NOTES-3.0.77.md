# StepDaddy Gateway 3.0.77

Supplement health restore: DaddyLive Special Events HTML schedule fallback, ntv.cx Falcon→wideiptv playback, and clearer Free-TV / Adult Swim / dulo status.

- **Special Events (sports)** — when `cache/tv/tv.json` 404s, parse the live homepage schedule (`/watch.php?id=`) so guides/events can populate again.
- **ntv.cx Falcon** — resolve path updated for `hesgoal.team` → `wideiptv.top` signed HLS (legacy hesgoaler `src:` path kept).
- **dulo.cx** — JWT can be pushed via settings; catalog still blocked when Cloudflare returns HTML instead of JSON.
- Free-TV / Adult Swim / iptv-org remain catalog-healthy; ntv live catalog is smaller upstream (~50 rows: CDN + Falcon; `dlhd` rows skipped as Daddy duplicates).

Validation: unit tests for HTML schedule + wideiptv extractors; signed release APK; ONN install `/health` verify.

Install the release APK over the existing release installation. User data is retained.
