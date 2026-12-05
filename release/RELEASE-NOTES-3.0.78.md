# 3.0.78

dulo.cx retired by default; Global Free TV + ntv.st catalog failover.

## Highlights

- **dulo.cx** — disabled on upgrade (Cloudflare/auth friction). Manual re-enable still available in Settings.
- **Global Free TV** — imports unique public HLS streams from `api.globalfreetv.com` and attaches high-confidence DaddyLive fallbacks.
- **ntv.cx / ntv.st** — paginated catalog fetch with ntv.st mirror; no new unique servers beyond Titan/Falcon already used.

## Notes

- Prefer Settings → Global Free TV for free HLS backups.
- ntv.st `dlhd` rows are skipped (already covered by DaddyLive).
