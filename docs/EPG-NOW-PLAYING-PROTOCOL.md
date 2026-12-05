# EPG Now-Playing Protocol (deterministic)

Goal: make the **currently playing** TiviMate stream show the correct guide title (100% repeatable).  
Never trust GatewayStock `currentChannel*` alone — it is often stale.

Device defaults: `DEV=192.168.1.167:5555`, gateway `http://127.0.0.1:3000` via `adb forward tcp:13000 tcp:3000`.

## Hard rules

1. **Identify first, map second.** Screenshot / on-screen logo / bug beats any prior chat guess.
2. **Write into the asset layer the playlist actually uses**, then **force channel re-parse**.
3. **Verify the playlist line** (`tvg-id="…"`) before claiming success.
4. Prefer **epgshare `*.HD.us2`** ids when iptv-org `*.us` ids only have stub `"Live programming"`.

## Procedure

### 0) Prep

```bash
DEV=${DEV:-192.168.1.167:5555}
adb connect "$DEV"
adb -s "$DEV" forward tcp:13000 tcp:3000
BASE=http://127.0.0.1:13000
mkdir -p /tmp/epg-now
```

Confirm EPG is alive: `curl -s "$BASE/health" | jq '{epgReady,epgProgrammeCount,epgAgeSeconds,version}'`.

### 1) Identify now-playing (unique)

Collect **all** of:

| Evidence | How |
|----------|-----|
| Screenshot | `adb -s "$DEV" exec-out screencap -p > /tmp/epg-now/screen.png` |
| Focus | `dumpsys activity activities \| grep -E 'ResumedActivity\|ar.tvplayer'` |
| GatewayStock | `adb forward tcp:14617 tcp:4617` → `curl -s http://127.0.0.1:14617/state` (**advisory only**) |
| Live stream id | gateway logcat: `tivimate-stream/{id}` / `channel={id}` / `prewarm ok channel=` |
| Playlist name | match logo/title on screen to `tivimate-playlist.m3u8` Movies row |

Record: **channelId**, **display name**, **stream URL**, **screenshot path**.

### 2) Confirm video identity

From screenshot / OSD:

- Network bug (LMN, MGM+, HBO, …)
- On-screen programme bug / title card if present
- Note conflicts (e.g. bug says “HAUNTED BY THE PAST” while US2 EPG says another title)

### 3) Find candidate EPG channel ids (now window)

```bash
curl -s -m 120 -o /tmp/epg-now/epg.xml.gz "$BASE/epg.xml.gz"
# Also keep a fresh US2 ripper when gateway guide is stubby:
# curl -sL -m 90 -o /tmp/epg-now/US2.xml.gz \
#   https://epgshare01.online/epgshare01/epg_ripper_US2.xml.gz
```

Parse programmes where `start ≤ now < stop` and title matches (case-insensitive, normalize `&apos;`).  
Also list **now** titles for network-family ids (`LMN*`, `MGM+*`, …).

### 4) Pick the single best `tvg-id` (ranked)

1. **Exact title match in the live window** on a feed id with real schedule density (>1 programme).
2. Else **same network family** id that is currently airing (US2 `*.HD.us2` preferred).
3. Else same country / closest name match — never keep a stub-only id (`Live programming` only).

Examples (2026-11-18):

| DaddyLive id | Bad (stub) | Good (US2) |
|--------------|------------|------------|
| `791` MGM+ / Epix | `MGMPlus.us` | `MGM+.HD.us2` |
| `389` LMN | `LifetimeMovieNetwork.us` | `LMN.HD.us2` |

### 5) Write override into the playlist asset layer

**Required APIs (all three):**

```bash
CH=<id>
TVG=<best-tvg-id>
NAME=<exact playlist tvg-name>

# A) id override
curl -s -X POST "$BASE/api/v1/overrides/epg-id" \
  -H 'Content-Type: application/json' \
  -d "{\"channelId\":\"$CH\",\"tvgId\":\"$TVG\"}"

# B) name overrides (playlist display name + short name)
curl -s -X POST "$BASE/api/v1/overrides/epg-name" \
  -H 'Content-Type: application/json' \
  -d "{\"channelName\":\"$NAME\",\"tvgId\":\"$TVG\"}"

# C) asset map the playlist builder merges
curl -s -X POST "$BASE/api/v1/assets/epg-id" \
  -H 'Content-Type: application/json' \
  -d "{\"entries\":{\"$CH\":\"$TVG\"},\"merge\":true}"

curl -s -X POST "$BASE/api/v1/assets/epg-name-overrides" \
  -H 'Content-Type: application/json' \
  -d "{\"entries\":{\"$NAME\":\"$TVG\"},\"merge\":true}"
```

**Critical wiring note (3.0.78):**  
`Channel.tvgId` is baked at DaddyLive parse time. Overrides update the mapper, but **cached channels keep the old tvg-id** until re-parse.

```bash
# MUST run after overrides — this is what makes the playlist stick
curl -s -X POST "$BASE/api/v1/actions/refresh-channels?force=true"
curl -s -X POST "$BASE/api/v1/actions/prewarm-playlist"
curl -s -X POST "$BASE/api/v1/actions/refresh-epg?force=true"
```

Poll until `epgAgeSeconds` resets near 0 **and** `epg.xml.gz` contains `channel="$TVG"` programme rows:

```bash
curl -s "$BASE/health" | jq '{epgProgrammeCount,epgAgeSeconds}'
# Must see real titles under $TVG — not only stub "Live programming"
```

If age never resets, the rebuild was skipped/deferred — re-issue `refresh-epg?force=true` after channels show the new `tvgId`, or restart HTTP (`/api/v1/actions/restart?scope=http`).

Verify mapper/API:

```bash
curl -s "$BASE/api/v1/channels/$CH" | jq '{id,name,tvgId}'
curl -s "$BASE/api/v1/assets/epg-id?layer=merged" | jq ".entries[\"$CH\"]"
```

Expect `tvgId` / merged entry == `$TVG`. If API still shows the old id, refresh-channels did not re-apply the mapper — stop and fix wiring before TiviMate.

### 6) Verify playlist line + guide

```bash
curl -s -m 120 "$BASE/tivimate-playlist.m3u8" | rg -n "tivimate-stream/${CH}\.m3u8" -B1
```

Pass criteria:

- `#EXTINF` line has `tvg-id="$TVG"`
- Served `epg.xml.gz` has programmes for `$TVG` (not just stub)
- Current programme title matches step 2/3 (or documented conflict)

TiviMate may need **Update playlist / Update EPG** (or channel re-tune) to pick up new `tvg-id`. Do **not** force-stop unless stuck.

### 7) Persist durable sources (repo)

When the mapping is confirmed:

- `app/src/main/assets/channel_epg_map.json` → `"$CH": "$TVG"`
- `app/src/main/assets/epg_name_overrides.json` → name → `$TVG`
- `app/src/main/assets/epg_id_bridge.json` → bridge stub iptv-org id ↔ US2 id
- `EpgChannelMapper.AUTHORITATIVE_ID_MAPPINGS` + `STALE_RUNTIME_ID_VALUES` for that channel

Code fix (post-3.0.78): `DaddyLiveClient.applyEpgOverrides()` + call from `setEpgIdOverride` / `setEpgNameOverride` so a full channel refresh is not required.

## Empty tvg-id programmes (fallback only)

Use this **only** after steps 5–6: playlist `tvg-id="$TVG"` is correct, `refresh-epg?force=true` finished, but served `epg.xml.gz` still has **0** `<programme channel="$TVG">` rows (or only stub `"Live programming"`).

**Do not** scrape or re-alias when `$TVG` already has real US2/epgshare density — leave the primary feed alone.

1. **Confirm emptiness** (not a stale download):
   ```bash
   curl -s -m 180 -o /tmp/epg-now/epg.xml.gz "$BASE/epg.xml.gz"
   python3 - <<'PY'
   import gzip,re,sys
   tvg=sys.argv[1]
   data=gzip.open('/tmp/epg-now/epg.xml.gz','rt',errors='replace').read()
   print(len(re.findall(rf'channel="{re.escape(tvg)}"', data)))
   PY
   "$TVG"
   ```
   Do **not** treat `epgAgeSeconds` alone as rebuild proof — after remap, age can keep climbing while a prior guide (without `$TVG` programmes) is still served, or programmeCount can jump without age resetting. Always re-download `epg.xml.gz` and count `<programme channel="$TVG">`.
2. **Prefer alias / bridge before scraping**: ensure `epg_id_bridge.json` maps playlist `$TVG` → feed ids that actually exist in US2 (e.g. `MGM+.HD.us2`, `LMN.HD.us2`). If US2 already has `$TVG` density but the gateway guide is empty, re-issue `refresh-epg?force=true` **after** playlist/API show the new `tvgId` (classic empty-merge: remap stuck ahead of the last successful merge). Never replace a working US2 channel id with a stub iptv-org id.
3. **Host US2 spot-check + premium extract** (source of truth for cable movies):
   ```bash
   # Fast path: scrape US2 into the gateway premium extract (MGM+/LMN/…)
   python3 scripts/fetch-us2-premium-epg.py --print-now
   # Writes app/src/main/assets/epg_us2_premium/extract.xml.gz
   # On-device gap-fill: Us2PremiumEpgCatalog (rebuilds from US2 feed cache, else bundled extract)
   ```
   Manual US2 download when debugging only:
   ```bash
   curl -sL -m 90 -o /tmp/epg-now/US2.xml.gz \
     https://epgshare01.online/epgshare01/epg_ripper_US2.xml.gz
   # If US2 has NOW programmes for $TVG but gateway does not → cache/merge bug, not missing schedule.
   ```
4. **Scrape / inject only if US2 (and bridge aliases) also lack `$TVG`**: pull an alternate schedule (tvtv.us East `site_id=65669` for MGM+ when the grid API is reachable, bundled grid, or other XMLTV), rewrite `channel=` / `<channel id=` to **exactly** `$TVG`, and merge into the gateway guide path. Keep primary US2 rows for every other id untouched.
5. **Re-verify** NOW title under `$TVG`, then persist bridge/mappings in repo (step 7).

Primary path remains: **US2 `*.HD.us2` → override → refresh-channels → refresh-epg**.  
Gateway gap-fill for empty premium ids: **`Us2PremiumEpgCatalog`** + `scripts/fetch-us2-premium-epg.py`.

## Failure checklist

| Symptom | Cause | Fix |
|---------|-------|-----|
| `/overrides/epg-id` OK but playlist still old `tvg-id` | Cached `Channel.tvgId` | `refresh-channels?force=true` then prewarm |
| `/api/v1/assets/epg-id-bridge` count 0 | Wrong asset type | Use `epg-id` / `epg-name-overrides`, not `epg-id-bridge` |
| Guide still “No information” | Stub iptv-org id | Switch to `*.HD.us2`, refresh EPG |
| Playlist `tvg-id` correct but **0 programmes** for that id | Empty merge (rebuild before remap stuck) / missing bridge / US2 gap | Re-download XML; `refresh-epg?force=true` after tvgId sticks; see **Empty tvg-id programmes** |
| `refresh-epg` OK but `epgAgeSeconds` never resets | Age signal lag / deferred write | Trust programme count + fresh `epg.xml.gz` row counts for `$TVG` |
| GatewayStock says wrong channel | Stock state stale | Trust screenshot + stream logs |
| Title on bug ≠ EPG now title | Promo bug / schedule skew | Prefer EPG now-title for guide; note bug text in report |

## Worked example (2026-11-18 ~03:00 ET)

1. Screenshot: **LMN** bug + “HAUNTED BY THE PAST” promo; not MGM+.
2. Playlist: **389** `US: LIFETIME MOVIES NETWORK HD` → was `LifetimeMovieNetwork.us` (stub).
3. US2 now: `LMN.HD.us2` → *He'll Never Find Me* (live window).
4. Set **389 → `LMN.HD.us2`**; also **791 → `MGM+.HD.us2`** (*The Preacher's Wife* on MGM+).
5. `refresh-channels?force=true` → API + playlist both show new `tvg-id`s.
6. After EPG rebuild: `MGM+.HD.us2` had **30** programmes; **NOW** = *The Preacher's Wife* (`20261118061000`→`20261118081500 +0000`).
7. Empty-merge for **389**: playlist already `LMN.HD.us2`, US2 had *He'll Never Find Me*, but served guide had **0** LMN rows until a second `refresh-epg?force=true` (verify via re-downloaded XML, not age alone) → **31** programmes.
8. TiviMate: update playlist/EPG to consume new ids.

**Note:** shipped `3.0.78` APK still bundled `389 → LifetimeMovieNetwork.us` / `791 → MGMPlus.us` (stubs) and has **no** `Us2PremiumEpgCatalog`. Workspace assets + runtime override + US2 premium extract fix that; next sideload must include `channel_epg_map` / `epg_id_bridge` / `epg_us2_premium`.

## Bulk Live programming / empty-stub sweep

Use when many playlist rows still carry iptv-org `*.us` ids with **0 programmes** (or only `"Live programming"`), not just one channel.

1. **Inventory** served `epg.xml.gz` + playlist:
   - playlist `*.us` with `programme count == 0`
   - playlist `*.us2` with `programme count == 0` (empty-merge — keep id, rebuild/bridge)
   - NOW titles equal to `Live programming` / `TBA`
2. **Match** each empty stub to a denser epgshare US2 id (prefer `*.HD.us2` / East national feeds; never Pacific-only when DaddyLive is East). Host probe:
   ```bash
   python3 scripts/fetch-us2-premium-epg.py --us2 /tmp/epg-now/US2.xml.gz --print-now
   ```
3. **If US2 has no honest hit**, search other feeds already used by the gateway before giving up:
   - `US_LOCALS1` for DMA callsigns (`WABC-DT.us_locals1`, `WCAU-DT.us_locals1`, …)
   - country feeds for mislabels (`Sky.News.HD.uk` on UK1 when the playlist row is UK Sky News)
   - US2 team/network siblings only when the playlist name clearly matches (e.g. Spectrum SportsNet → Lakers feed, SportsNet LA → Dodgers feed)
   - Never map FanDuel RSNs / Big Brother cams / orphan GetTV / Rally TV to a different network’s guide.
4. **Batch apply** protocol step 5 (id + name overrides + `assets/epg-id` + `assets/epg-name-overrides`) for all remaps in one pass, then **one** `refresh-channels?force=true` → prewarm → `refresh-epg?force=true`.
5. **Verify** with a fresh `epg.xml.gz` download (do not trust `epgAgeSeconds` alone on ONN). Confirm programme counts + NOW for 389/791 and a sample of remaps. If age never resets after ~2–3 minutes, `restart?scope=http` then re-issue `refresh-epg?force=true` (ONN can defer rebuilds while still serving the old guide).
6. **Persist** the same ids into `channel_epg_map.json`, `epg_name_overrides.json`, `epg_id_bridge.json`, `EpgChannelMapper.AUTHORITATIVE_ID_MAPPINGS` / `STALE_RUNTIME_ID_VALUES`, and expand `Us2PremiumEpgConfig` + `fetch-us2-premium-epg.py` when ids are premium cable.
7. **Leave unmatched** when no feed has an honest schedule (regional FanDuel RSNs, GetTV, Rally TV, Pac-12 after shutdown, Big Brother cams). Do not invent mappings.

Empty-merge root cause seen 2026-11-18: playlist already on `LMN.HD.us2` while the last successful rebuild predated that remap (or rebuild was stuck); US2 had the schedule. Fix = remapped set present → successful `refresh-epg?force=true` (and, next APK, `Us2PremiumEpgCatalog` gap-fill + non-partial `extractCovers`).
