# Canned answers from the fixture apps (079)

Real answers of the DTA command line (`--json`, so the same JSON the daemon gives every client) taken on an
Android emulator (API 37) from the fixture apps built with DTA injected (`dta run`, sidekick 1.0.0-SNAPSHOT).
They feed pure-function tests (sequence labels, initiator rows, value summaries, column widths, script view).
One folder per fixture:

| Folder | App | Stack |
|---|---|---|
| `weather-hilt` | io.yamsergey.dta.apps.weather.hilt | Hilt, Retrofit + OkHttp, OkHttp WebSocket, Room, Preferences DataStore, Compose |
| `weather-metro` | io.yamsergey.dta.apps.weather.metro | Metro, Ktor client (CIO) + WebSocket, Room, Preferences, Compose |
| `broker-koin` | io.yamsergey.dta.apps.broker.koin | Koin, OkHttp + WebSocket, SQLite, Compose |
| `channel-fixture` | io.yamsergey.dta.fixture.channel | Views and Compose, OkHttp / HttpURLConnection / WebSocket actions, plain / Room / SQLCipher databases, SharedPreferences (plain and encrypted), DataStore (preferences and proto), a ViewModel |
| `plain-app` | io.yamsergey.dta.fixture.plain | one Activity, OkHttp (no ViewModel, no database) |

Files in each folder:

- `network-list.json` — `network list` of the app's current run (all entries, HTTP and WebSocket).
- `network-entries/<n>.json` — `network entry <id>` for 9 to 14 varied entries: distinct method and path, same path
  with different queries, a WebSocket connection and a message, entries with an initiator stack (Retrofit,
  coroutines, Compose, plain threads, Ktor, OkHttp, HttpURLConnection callers). `<n>.intervened.json` is an entry
  a network script changed (`intervention` with handlers, delayMs, description); only `weather-hilt` has one.
- `script-status.json` — `network script status` (an active script on `weather-hilt` and `weather-metro`;
  on `weather-metro` the status says `notApplied`: the script does not apply to Ktor CIO traffic; no script on the others).
- `timeline-sequence.json`, `timeline-events.json` — `timeline sequence --limit 2000` and `timeline events --limit 500`
  (the timeline switched on for the app with `timeline enabled on`, then the app started fresh).
- `viewmodels/list.json` — `runtime viewmodels`; `viewmodels/<Class>.<property>.json` — `runtime viewmodel <id>/<property>`
  for every property holding an object or a collection (not references).
- `data/list.json` — `data list`; `data/<db>.schema.json` (`data db schema`), `data/<db>.<table>.rows.json`
  (`data db query "SELECT * FROM <table>"`), `data/<store>.prefs.json` (`data prefs read`), `data/<store>.proto.json` (`data proto read`).
- `apps.json` — `apps`.

How they were taken: the apps backend of the fixtures on 127.0.0.1:8090 (`adb reverse`), the app driven with its own
launch actions (`am start --es action open:oslo`, `buy:ACME:2`, ...) and a few `adb shell input` taps and text
(weather search with the queries os, li, to, par, lis; broker watch / open / buy / sell / details / tabs; plain-app Fetch
four times; channel-fixture network actions syncGet, asyncPost, urlConnectionGet, notFound, gzipGet, okWsSession,
queryRace, longQueryGet, sameQueryTwice, queryBurst, timedGet against the apps backend, whose answers are 404 there).
The script on the weather apps: `function onResponse(res, req) { if (req.url.indexOf("/weather/places?q=lis") >= 0) {
description("slow search for lis"); sleep(1500); } }`.

Known limits:

- The command line is an agent client, so the answers are redacted for agents: app values (strings, numbers inside
  ViewModel state, preferences, rows) are `[redacted len=N #fingerprint]`; keys, types, ids, counts and structure are
  real. Tests that need readable values must build them by hand from these shapes.
- The broker app has no chart range switch in this build; its screens were driven through the actions above.
- The channel-fixture's own test server was not running: its HTTP calls went to the apps backend and got 404.
- Host-specific values: none of the files holds a host path; device paths (`/data/user/0/<package>/...`) stay.
