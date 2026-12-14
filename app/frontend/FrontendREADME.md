# OMS Trading Terminal — Frontend

A React + TypeScript trading terminal for a practice Order Management System. It renders a
live depth ladder, a trade tape, a candlestick price chart, and manual order-entry /
open-orders panels across two routed pages, driven entirely by a single WebSocket
connection to the Java backend — no polling, no REST.

This is the frontend edge of a full-stack portfolio project. The backend is a low-latency,
lock-free matching engine (LMAX Disruptor ring buffers, a hand-rolled FIX tag-value gateway,
a Netty WebSocket server); this app *consumes* its `BOOK`/`EXEC` frames and *produces*
`NEW`/`CANCEL` frames. It adds no trading behaviour of its own.

---

## Architecture

The frontend is a pure protocol edge over one socket. Outbound, an order flows
`React form → NEW/CANCEL JSON (integer units of $0.0001) → WebSocket`; server-side that JSON
is transcoded to FIX 4.2, framed onto the inbound Disruptor ring, matched by the
single-threaded engine, and the results are published back onto the outbound and snapshot
rings, reserialized to JSON, and pushed to every connected client. Inbound, the app narrows
each raw frame in exactly one place (`protocol/messages.ts`), a pure reducer
(`state/reducer.ts`) folds frames into book/tape/myOrders state plus session aggregates
(`sessionVolume`, `sessionOpenPx`, the session high / low / trade-count accumulators, a
client-assigned `msgSeqNum`) and a capped FIX/EXEC inspector log (`inspectorLog`), and a
single `useOrderBook` hook owns the socket lifecycle (connect, capped-backoff reconnect,
dispatch). Every price is an integer number of units of $0.0001 internally and on the wire
(the one-cent tick is 100 units); dollars exist only at the render/parse edge, converted with
string arithmetic so no floating-point error ever reaches a price, and a sub-penny midpoint
print renders with up to four decimal places. **`BOOK` frames are the sole authority on book
state; `EXEC` frames are notifications only** — the two never cross-contaminate.
Market by order (L3) takes a third path of its own: `parseInboundFrame` routes L3 frames
away from the main reducer to a pure L3 reducer (`state/l3.ts`) run by a driver at the
socket edge (`state/l3Driver.ts`), and only the Book Reader at L3 reads it (see
[Book Reader at L3](#book-reader-at-l3)).

---

## Pages

The terminal is two routed pages behind one socket. `main.tsx` mounts `BrowserRouter`;
`App.tsx` owns the socket and renders the persistent header strip and navbar above
`<Routes>`, so a route change swaps only the body beneath them. `/` redirects to `/trading`.

**That placement is load-bearing.** The single `useOrderBook` instance, the reducer state,
the book, the tape and every session aggregate live above the router, so moving between
pages does not reconnect the socket, reset the book, or lose a single print.

| Route | Page | Contents |
|---|---|---|
| `/trading` | Trading terminal | Book Reader (L1, L2 or L3), depth curve, trade tape, order-entry ticket, open-orders blotter, cancel-by-ID, FIX inspector |
| `/charts` | Charts | Candlestick, line, footprint or liquidity heatmap chart with volume and VWAP (left region), session stats and a second order-entry ticket (right region). The pre-rename `/chart` redirects here. |

What does *not* survive navigation is page-local UI state, because leaving a route unmounts
the page: the FIX inspector's open flag, and anything held inside a panel, including a
half-typed ticket. That is a deliberate consequence of keeping the socket above the router
rather than a defect, and it is the one thing to expect when switching pages mid-order.

`App.tsx` stays the sole place a `clOrdId` is minted and the sole caller of the frame
builders. Both pages receive state slices and bound handlers, never the encoders, so the two
order-entry tickets are two consumers of one submit path, not two owners of it. An order
placed on the Charts page is indistinguishable on the wire from one placed on the
Trading page, lands in the same blotter, and its fill prints on the same tape, the same
chart and the same session stats.

---

## Screenshots

<!-- Capture on a running stack (backend on :8080, frontend on :5173) and drop the files in docs/img/ -->

- **Populated depth ladder + Live badge** — after placing a resting order
  `![Depth ladder](docs/img/ladder.png)`
- **A fill in the trade tape** — after crossing that order
  `![Trade tape](docs/img/tape.png)`
- **Open orders with a cancellable row**
  `![Open orders](docs/img/open-orders.png)`
- **Short GIF: place → cross → cancel round-trip**
  `![Round-trip demo](docs/img/demo.gif)`
- **Candles with the volume pane and VWAP** (Charts page)
  `![Price chart](docs/img/chart.png)`
- **Side panel: session stats above the panel ticket**
  `![Side panel](docs/img/side-panel.png)`

---

## Running the stack

Bring up the backend first, then the frontend. The frontend connects on load and will sit in
a reconnecting state until the server is up.

### 1. Backend (Java matching engine + WebSocket server)

The server's entry point is `Main` at the root of `src/main/java` (no package). It binds
`ws://localhost:8080/ws` and logs the endpoint plus copy-pasteable sample order JSON on
startup.

- **From IntelliJ (recommended):** open the Maven project at the repo root, let it sync
  dependencies, then run `Main` via the green gutter arrow (or right-click → *Run 'Main'*).
- **Port:** defaults to `8080`; override with a single program argument
  (e.g. run config program arguments `9090`, or `<arg>` on the CLI). Unparseable input logs a
  warning and falls back to `8080`.
- **CLI alternative:** if the `exec-maven-plugin` is configured in the pom,
  `mvn compile exec:java -Dexec.mainClass=Main` runs it from a terminal. If that goal isn't
  wired, use the IntelliJ run above (it assembles the classpath — Netty, Jackson, Disruptor,
  SLF4J — for you).

The venue's local endpoint is **`ws://localhost:8080/ws`** (no TLS, so `ws://`, not
`wss://`; §3.6, demo only). The terminal itself connects to the same-origin `/ws`, which the
dev server proxies there; in production it is `wss://davidsexchange.com/ws` through Caddy (see
[Same-origin URLs](#same-origin-urls-p16-4)).

### 2. Frontend (this app)

Requires **Node 20.19+ or 22.12+** (Vite 8). Check with `node -v` first.

```bash
cd frontend          # run every command from inside frontend/, never the repo root
npm install          # first run only; commits package-lock.json
npm run dev          # → http://localhost:5173
```

Other scripts:

```bash
npm test             # vitest run — the pure + component suites
npm run test:watch   # vitest in watch mode
npm run build        # tsc (strict typecheck) && vite build
```

### Same-origin URLs (P16-4)

The terminal talks only to paths on its own origin, never to a hard-coded host:

| Path | What it is |
|------|------------|
| `/ws` | the venue's WebSocket (orders, BOOK, EXEC, TRADE) |
| `/api/...` | the venue's read-only reports |
| `/health` | the venue's status |
| `/market/ignition` | the reference market open for the header (below) |

`useOrderBook` defaults to `/ws` and resolves it against the page with the pure `resolveWsUrl`
(`wss:` under `https:`, `ws:` otherwise), because a relative URL in the `WebSocket` constructor is
not safe in every browser. `VITE_WS_URL` is an optional override of the WebSocket endpoint only
(unset in the tracked `.env`, so no backend host is baked into a build).

**In production** (`https://davidsexchange.com`) Caddy serves the built `dist/` and proxies exactly
those four paths to the venue on the same host, so the page, the socket (`wss://davidsexchange.com/ws`)
and every fetch share one origin: no CORS, no host in the bundle. React routes such as `/charts` load
directly, because Caddy falls back to `index.html`.

**In development** `npm run dev` mirrors that: the Vite dev server proxies the four paths (WebSocket
upgrades included) to the venue at `EXCHANGE_BACKEND_URL`, default `http://localhost:8080`. Only
`EXCHANGE_`-prefixed variables are loaded for it, so nothing reaches the browser. To target a venue
on another port (for example the scratch venue on 18080), set it in the shell or in
`frontend/.env.local`:

```
EXCHANGE_BACKEND_URL=http://localhost:18080
```

`npm run build` runs a postbuild check (`scripts/checkDist.mjs`) that fails the build if `dist/`
contains `localhost:8080`, `ALPACA_` or `APCA-`. After a deploy, `deploy/deploy.sh --check` repeats the
check on the files Caddy actually serves (no `localhost:<port>`, `127.0.0.1`, `ALPACA_` or `APCA-`, and
neither Alpaca key value). The bundle does contain a bare `http://localhost`: it is React Router's
URL-parsing base, not a backend host.

### The ignition route (P16-3)

For the header Open field (P11), the terminal fetches the venue's `GET /market/ignition`, which
answers `{"symbol":"ASML","openPx":<price units>,"date":YYYYMMDD}` with prices in $0.0001 units like
every other price on the wire. The venue fetches the open from the Alpaca market-data API with
credentials held only by the backend (`ALPACA_KEY_ID` and `ALPACA_SECRET_KEY`; on the server in
`credo.env`, locally at Windows user scope, so restart the IDE and terminals after setting them) and
caches it per New York trading date, so it calls Alpaca about once a day however many browsers open.
The frontend holds no credential and `vite.config.ts` loads none.

- **200:** the Open field shows the value.
- **503 `UPSTREAM_UNAVAILABLE`** with `Retry-After` while nothing is cached: `useIgnitionPrice` waits
  the `Retry-After` (clamped to 1 to 60 s), up to 10 attempts.
- **404:** the venue has no keys, so it behaves as if the route did not exist; the Open field shows
  the dash and everything else runs unchanged.
- Any other failure keeps the single 2 s retry, then the dash.

The bots read the same route (P16-5), so they no longer need `frontend/.env.local`.

---

## Wire contract

Single instrument (`ASML`). **Integer units of $0.0001 in both directions; no floats on the wire.**
No symbol/heartbeat/session fields on outbound server frames (no FIX session management).

### Client → server

```jsonc
// NEW (limit): price is integer units of $0.0001 (150.00 = 1500000); the server
// transcodes to FIX decimal dollars. ordType LIMIT|PEG_MID, tif GTC|IOC|FOK,
// maxFloor is the iceberg display size (0 for a plain order).
{ "type": "NEW", "clOrdId": 1, "side": "BUY", "ordType": "LIMIT", "tif": "GTC",
  "price": 1500000, "qty": 10, "maxFloor": 0, "symbol": "ASML" }

// NEW (midpoint peg): no price of its own, so price is -1 and maxFloor is 0.
{ "type": "NEW", "clOrdId": 2, "side": "BUY", "ordType": "PEG_MID", "tif": "GTC",
  "price": -1, "qty": 10, "maxFloor": 0, "symbol": "ASML" }

// CANCEL — origClOrdId is the resting order being cancelled
{ "type": "CANCEL", "clOrdId": 3, "origClOrdId": 1 }

// L3 (market by order), opt-in. Their own serializer (serializeL3ClientFrame), written
// straight to the socket: they never advance the FIX MsgSeqNum or mint a clOrdId.
{ "type": "L3_SUBSCRIBE" }      // while subscribed: a resync, a fresh snapshot
{ "type": "L3_UNSUBSCRIBE" }    // no reply
```

### Server → client

```jsonc
// BOOK: authoritative, wholesale book state (a full snapshot every frame), at most
// maxLevels levels a side (the venue's BOOK_DEPTH_LEVELS, 60 in production), best first.
// -1 tops and empty arrays on an empty side. bids highest-first, asks lowest-first.
// lastSeq is the last EXEC seq the book reflects. A frame without maxLevels reads as 20.
{
  "type": "BOOK",
  "bestBid": 1500000,
  "bestAsk": -1,
  "maxLevels": 60,
  "bids": [[1500000, 10]],
  "asks": [],
  "lastSeq": 7,
  "timestamp": 123456789
}

// EXEC — all nine fields ALWAYS present; -1 for not-applicable (keys are never omitted).
// execType is the full enum name.
{
  "type": "EXEC",
  "execType": "ORDER_FILLED",
  "orderId": 2,
  "tradeId": 1,
  "price": 1500000,
  "filledQuantity": 4,
  "remainingQuantity": 0,
  "aggressorOrderId": 2,
  "passiveOrderId": 1,
  "timestamp": 123456790
}
```

`execType` is one of `ORDER_ACCEPTED`, `ORDER_FILLED`, `ORDER_PARTIALLY_FILLED`,
`ORDER_CANCELLED`, `ORDER_REJECTED`, `ORDER_EXPIRED`. `ORDER_ACCEPTED` also carries `ref`,
the order's public reference in L3 (the inbound seq of its NEW); the parser keeps it, as an
optional `ref`, only on `ORDER_ACCEPTED` and only when it is a safe integer.

```jsonc
// L3: only to a client that sent L3_SUBSCRIBE. No owner, clOrdId or participant, ever.
// Snapshot levels best first, orders in queue order as [ref, qty]; refs are signed.
{ "type": "L3_SNAPSHOT", "seq": 812, "execSeq": 16620411, "businessDate": 20261211,
  "timestamp": 1797022800123456789,
  "bids": [[2301500, [[16619877, 300], [-2, 100]]]], "asks": [[2301600, [[16620001, 500]]]] }
// event ADD | EXECUTE | DELETE; every key always present; tradeId -1 unless EXECUTE.
// qty: displayed size on ADD, executed size on EXECUTE, size removed on DELETE.
{ "type": "L3", "seq": 813, "event": "EXECUTE", "ref": 16620001, "side": "SELL",
  "price": 2301600, "qty": 200, "tradeId": 694301, "execSeq": 16620412,
  "timestamp": 1797022800223456789 }
{ "type": "L3_DROPPED", "reason": "SLOW", "seq": 813 }          // or UNAVAILABLE, RESET
{ "type": "L3_REJECTED", "reason": "INTERVAL", "retryAfterMs": 1400 }   // or UNAVAILABLE
```

A full fill ends with its last EXECUTE (at 0 displayed the order leaves its level), so DELETE
always means a cancel; an iceberg refresh is EXECUTE to 0, then ADD with the same `ref` at the
back; midpoint pegs never appear. The L3 `seq` is gap-free and does not reset at the date
roll. `parseL3Frame` validates every key strictly (safe integers for refs, seqs, `execSeq`,
`tradeId`, prices and sizes; snapshot levels non-empty and strictly best first, no repeated
ref, at most 100,000 orders) and `parseServerFrame` still returns null for every L3 type.

`ORDER_EXPIRED` is the IOC/FOK terminal report: zero or more fills, then exactly one
`ORDER_EXPIRED` carrying the unfilled quantity in `remainingQuantity`. An IOC or FOK order
is never `ORDER_ACCEPTED`, so its remainder never appears as a resting row.

The client always sends `ordType`, `tif` and `maxFloor`; the server defaults a missing
`ordType` to `LIMIT`, `tif` to `GTC` and `maxFloor` to `0`, and drops a frame whose value is
unknown. A price on the one-cent tick renders at two decimal places; a sub-penny price,
which only a midpoint execution produces, renders at up to four (for example `100.005`).

### Correlation facts (confirmed against the backend, not assumed)

- **The client owns order IDs.** `clOrdId` is monotonic, numeric, seeded at `Date.now()`, and
  generated in exactly one place. It is echoed back as EXEC `orderId`
  (a `BUY` sent as `clOrdId 1` returns `ORDER_ACCEPTED orderId 1`).
- **On a fill, EXEC `orderId` is the aggressor** (incoming) order; `aggressorOrderId` /
  `passiveOrderId` name both sides; `price` is the **passive resting price**;
  `remainingQuantity` is the aggressor's remaining size.
- **`ORDER_CANCELLED` carries `orderId == origClOrdId`** — the cancelled resting order's id,
  not the cancel request's own `clOrdId`.

---

## Behaviour you should know (honest caveats)

These are real properties of the running system, documented rather than glossed:

- **Order entry carries the full order menu.** The ticket has a side, a time in force (GTC,
  IOC, FOK), an order type (Limit or Mid peg), a price on the one-cent tick, a quantity,
  and, for a resting GTC limit order only, an optional Display quantity that makes it an
  iceberg (shown only then, and normalised away when it equals the full quantity). Choosing
  Mid peg disables the price field, its chips and its nudges, shows `MID`, and submits with
  no price of its own. Local validation mirrors the venue's combination rules, so the ticket
  cannot send a combination the server would reject (an iceberg is GTC-only; a peg takes no
  price and no display size). The blotter adds a Type column (`LMT`, `ICE`, `MID`) and a TIF
  column, and shows `MID` in the price column for a peg.

- **An IOC or FOK order ends in `EXPIRED`, never rests, and cannot be cancelled.** A GTC
  order rests and shows in Open Orders; an IOC order fills what it can at once and its
  remainder expires; a FOK order fills completely or expires with the book untouched. Either
  way the terminal report is `ORDER_EXPIRED` (distinct from a cancel), and the blotter
  renders `EXPIRED` as a terminal, non-cancellable status. An expired order is never
  `ORDER_ACCEPTED`, so its unfilled remainder never appears as a resting Open Orders row.

- **Hidden size is honest on the ladder but not on the execution stream.** `BOOK` frames
  never reveal an iceberg's reserve or a midpoint peg, so the ladder shows only an iceberg's
  tip and no peg at all. But `EXEC` frames are pushed to every connected client, not just
  the session that placed the order, and an `ORDER_ACCEPTED` or a fill carries the order's
  total remaining quantity, so any client reading the stream can infer an iceberg's reserve
  or a resting peg's size. This is a venue-side limitation (a real exchange sends execution
  reports only to the owning session) and needs per-participant routing, which is out of
  scope.

- **`BOOK` is authoritative; `EXEC` is a notification.** EXEC and BOOK arrive on independent
  Disruptor consumers with separate sequence counters, so **they can interleave out of order**
  — a BOOK can be written before an EXEC with an earlier timestamp. The client never infers
  book state from EXEC arrival order and never merges EXEC into the book. This is the single
  load-bearing constraint of the frontend.
- **A passive resting order receives no EXEC of its own.** The engine fires one fill event per
  trade, and that one event names both sides (`aggressorOrderId` and `passiveOrderId`, with
  both participant ids on the venue's side since Phase 15); only the aggressor gets an EXEC of
  its own, and the event's `remainingQuantity` is the aggressor's. The blotter matches
  `passiveOrderId` (P7-8): on a fill where it names one of your own orders, the row's remaining
  quantity is decremented locally by that fill's `filledQuantity`, and the row transitions to
  PARTIALLY_FILLED or FILLED accordingly. The passive side's remaining quantity is derived, not
  reported; a per-passive EXEC would be a server change and remains out of scope.
- **Session change is measured against the session's first trade, never a previous close.**
  There is no daily close on the wire (single session, no persistence across runs), so the
  header's session-change figure, set once by the session's first fill and held in reducer
  state, is labelled *session change*, not daily change, and never presented as one. It resets
  only when the app reloads (a fresh in-memory session), not on a reconnect.
- **A freshly (re)connected client sees the book at once.** The venue sends its cached latest
  BOOK to every channel on connect, then one BOOK per inbound command. The client reconnects
  with exponential backoff. On a socket drop the last-known book stays on screen, frozen and
  dimmed as stale, until the BOOK sent on reconnect replaces it.
- **`timestamp` is epoch nanoseconds.** Frames are stamped by `EpochNanoClock`, which anchors
  once at server startup (capturing `System.currentTimeMillis()` and `System.nanoTime()`
  together) and thereafter serves `anchorEpochNanos + (System.nanoTime() - anchorNanos)`. The
  value is true Unix epoch nanoseconds and renders directly as wall-clock time. Because the
  transform is affine, inter-event deltas stay exact. The one caveat is anchor drift: the
  anchor is captured once, so the clock does not follow wall-clock adjustments (NTP step or
  slew) made after startup, and over a long-running session its absolute value can drift from
  true wall-clock by the accumulated correction. Relative ordering and deltas are unaffected.
- **The system is FIX inbound, JSON outbound, and the FIX inspector says so plainly.** The
  server parses inbound FIX (`35=D` NEW, `35=F` CANCEL) but builds no outbound FIX; execution
  reports leave the server as JSON `EXEC` frames, never as a `35=8` (ExecutionReport) tag-value
  message. The inspector's IN/OUT badges mean order-flow direction at the matching system: a
  FIX packet is inbound to the engine, an EXEC report is outbound from it, not the browser
  WebSocket direction, where both arrive as inbound WebSocket messages. Inbound entries show
  the real echoed FIX bytes the server parsed (P7-2); outbound entries show the actual EXEC
  JSON, labelled as such, never a fabricated FIX message.
- **The Open field is the instrument's official daily open, from Alpaca through the venue.** On
  app load a dedicated hook fetches `GET /market/ignition`, which the venue answers with the open
  already in integer units of $0.0001 (it converts Alpaca's `dailyBar.o` exactly, rounding to the
  cent), and shows it in the header Open field. A 503 means the venue has not cached it yet: the
  hook waits the `Retry-After` (1 to 60 s) and tries again, up to 10 calls in all.
  It is a distinct quantity from Chg: Chg is the session change against the engine's first
  trade and is not re-anchored to the market open, so the header never conflates the two
  opens. If the venue cannot reach Alpaca, the credentials are unset, or the value is unusable,
  Open shows the empty marker and Chg is unaffected. The fetch is off the socket entirely and never
  runs on the hot path, and it is fetched once per app open (it does not roll across a
  trading-day boundary without a reload).
- **No server reject feedback for malformed input.** Bad orders are logged and dropped
  server-side with no message back to the client, so the UI validates price/quantity locally
  before sending (`> 0`, `≤ 2` decimal places, positive integer qty). `ORDER_REJECTED` can
  still arrive (e.g. cancelling an unknown order) and is handled if it does.
- **The chart draws candles from a bars slice that is independent of the tape cap.** The
  reducer folds every fill into open, high, low, close, volume bars at four sizes (5s, 15s,
  1m and 5m) in `state.bars`, alongside the tape rather than from it, because the tape holds
  only the newest 200 prints: at 1m bars that might be a few candles. Each size keeps up to
  500 closed bars (about 41 minutes at 5s, 41 hours at 5m), so switching size is instant and
  each keeps its own history. Buckets are aligned to the clock, `floor(timestamp / size)` on
  the epoch-nanosecond EXEC timestamp, so a 15s bar opens at :00, :15, :30 and :45 and a 1m
  bar on the minute, exactly as on a real terminal. A quiet stretch is a gap, never an
  invented flat bar.
- **The time axis reads like TWS or Bloomberg.** Ticks fall on round clock steps (5s up to
  1h, then hour multiples) chosen so labels sit at least 80px apart; in candle mode a step
  is always a whole number of bars. Labels read `HH:MM` at a step of a minute or more and
  `HH:MM:SS` below, in 24-hour local time. The first label, and any tick that crosses
  midnight, shows the date instead (`Fri 13 Nov`) as a small head tile. The crosshair's
  time tag keeps the full `HH:MM:SS`. Both chart modes follow the same rules.
- **Session VWAP is exact.** The reducer keeps `sessionNotional` (the sum of price times
  quantity) as a BigInt, because at $0.0001 units a long session passes
  `Number.MAX_SAFE_INTEGER`. VWAP is notional over volume, rounded half up to a $0.0001 unit
  for display; it is a statistic, never an order price. Each bar records the session VWAP
  after its last fill, which is what the VWAP line draws, and the side panel's VWAP row
  reads the same accumulator, so the line, its axis tag and the panel always agree.
- **Chart settings are per surface.** The Charts page and the floating chart window on the
  Trading page each keep their own chart type (Candles by default, or Line), bar size (15s
  by default) and indicators (Volume and VWAP), persisted under `hpse.v1.priceChart.*` and
  `hpse.v1.priceWindow.*`. The display settings (background, colours, area fill, wicks)
  stay shared. Volume is a lower pane and draws only in candle mode; the window allows one
  lower pane and the page three.
- **The band is a toolbar.** The chart's header band reads `View ▾` (Charts page only:
  View in trading), the chart type picker with its icon, the bar size picker (candles
  only), an Indicators button whose popup holds the same rows as the gear's Indicators
  category, and the gear. They are shortcuts to the gear popup's persisted keys, so the
  two always agree. The floating window's band is compact (icon-only chart type and
  Indicators, no View) and fits its 360px minimum width without wrapping. Every list
  opened from the band sizes to its content, at least as wide as its button, and opens
  under it with the left edges aligned unless that would run past the panel's edge.
- **Colours are the user's to choose.** Up candle, down candle, line colour and fill
  colour each come from one 42-swatch palette, with a Recent row of the last four picks
  and a Hex field for any `#RRGGBB`. The defaults are the direction colours (`#00ff00` /
  `#ff0000` on black, `#1f9d3a` / `#d40000` on white); a picked candle colour applies on
  both grounds, the volume columns follow it at 60% opacity, and the last-price tag picks
  its ink by luminance. Wicks match the body or turn grey. Reset colors in the gear popup
  restores the defaults. All of it persists (`hpse.v1.priceChart.candleUp`, `.candleDown`,
  `.wicks`, `.recentColors`, alongside the existing `.lineColor` and `.fill`).
- **Wheel to zoom, drag to pan.** The mouse wheel over the plot zooms (the page does not
  scroll there; it does elsewhere): wheel up widens the candles toward the newest bar,
  wheel down narrows them, between 3px and 40px a slot, and the price axis refits to the
  bars in view. Dragging the plot pans in whole bars, never past the newest bar nor the
  oldest one held. Once the newest bar is off screen the chart stops following new bars and
  a Latest button returns it to live, as does dragging back to the right edge. Line mode
  zooms and pans a time window over the tape the same way. Zoom and pan are per surface
  and never persisted.
- **The Charts page draws at its real size.** The page chart lays out at its measured box
  (a 12:5 plot), as the floating window always has, so its axis text is its true 10px
  rather than a scaled-up drawing, and a price label never collides with the volume
  pane's labels.
- **Line mode is bounded to the last 200 prints, and a reference line never widens the
  domain.** Line mode plots `state.tape`, which the reducer caps at `TAPE_CAP` (200), so it
  is a chart of the most recent 200 trades rather than of the whole session; past the cap the
  left edge advances as old prints age out. Candle mode's domain comes from the visible bars'
  highs and lows, and neither mode widens it for a reference line or for VWAP (an off-scale
  VWAP is clipped and its tag pins to the axis edge). Two dashed reference lines can appear: the
  engine's first-trade anchor (the same value the header Chg uses) and the Alpaca market
  open. Each draws only when its price falls inside the domain the prints themselves set, and
  is silently omitted otherwise. That guard does real work rather than defending against a
  rounding edge: the synthetic book trades near $100 while the instrument's real market open
  sits near $1740, so the market-open line is usually out of domain and correctly absent. An
  empty tape (or no bars, in candle mode) plots a quiet "No trades yet" frame and a single
  print plots its marker with no line, so no degenerate case produces a NaN path.
- **Your own activity is on the chart (Phase 18).** Three overlays sit on both chart
  surfaces. **Executions** marks each of your fills (a blue up triangle under a buy, a red
  down triangle over a sell) at its bar, stacking up to three per bar and then showing a
  count. **Orders** draws each working order as a dashed line at its price (a peg dotted at
  the live mid, which can be a half cent) with a tag such as `BUY 100/500 LMT`; an order off
  screen is a pinned arrow tag. **Bid/Ask** (off by default) draws the best bid and ask over
  time as step lines. Ownership is one test, made in the reducer: an order is yours when this
  terminal sent it. Bots' and other terminals' orders never show. Fills are recorded in the
  reducer when they arrive (`myFills`, capped at 1,000 for the markers) and folded into exact
  per-order totals that are never capped.

- **Order flow reads the aggressor's side from the wire, and "session" means since the tab
  loaded (Phase 19).** Every fill frame carries `aggressorSide`, so each bar splits its volume
  into buyer-initiated (offers lifted) and seller-initiated (bids hit) shares; nothing is
  inferred from price against the quote, and a fill without a side counts in volume only.
  The Charts page adds three tools, all off by default: **Volume profile** (the session's
  volume at each price as a grey histogram on the right of the price area, with the point of
  control and the 70% value area), **CVD** (a lower pane of the cumulative buy-minus-sell
  delta, which each bar records after its last fill) and **Footprint** (a chart type at 1m
  and 5m: each bar a column of `sell x buy` rows, a diagonal imbalance tinted in the
  dominant side's direction colour). The profile, CVD and bars all start when the tab
  loads: there is no backfill, so a reload starts them empty, and the volume at each
  price is the browser session's, not the venue's trading day. Footprint keeps per-price
  detail only for the newest 120 bars at 1m and 5m; an older bar draws as a plain outline
  marked `no detail`.
- **The liquidity heatmap records the book from when the tab connects (Phase 20).** The
  Charts page's Heatmap chart type draws the L2 book over time: each 250 ms column is the
  book at that moment, each cell's brightness its resting size (log scale, the visible
  window's 98th percentile as white, Low/Normal/High contrast), with trades as bubbles
  outlined in the aggressor's side colour and the best bid and ask as lines. It keeps the
  last 10 minutes. The venue sends only the top 20 populated levels a side, so past a full
  side's 20th level the size is unknown and the readout says `beyond depth`; midpoint pegs
  never appear in depth. The history is recorded at the socket edge (not in the reducer),
  on the venue's timestamps, so a background tab loses nothing; a reload starts it empty,
  and a dropped connection shows as a gap. It always draws on black.
- **Moving averages and Bollinger bands are on both chart surfaces, with editable
  parameters (Phase 19).** SMA, SMA 2, EMA, EMA 2 and Bollinger draw on bar closes in the
  bar chart types. Their lengths (and the Bollinger width, shown as a standard deviation)
  are edited in the settings view's Price folder and persist per surface; a bad stored
  value falls back to that parameter's default alone. The EMA is recomputed over the
  retained 500 bars, so with a length near 500 its values shift slightly as old bars age
  out.

- **Drag an order line to reprice it, and it is sent as a cancel then a new order.** The engine
  accepts new and cancel only (no 35=G), so Confirm Modify in the Modify order popup cancels
  the order, waits for `ORDER_CANCELLED`, then sends a new order at the dropped price for the
  quantity still remaining at that moment, with the original TIF and iceberg display. The new
  order joins the back of the queue. The race is handled in a pure state machine in the
  reducer (`reprice.ts`): a fill that completes the order first sends nothing ("Modify not
  sent: order filled"); a refused cancel (the venue answers a cancel on a filled order with
  `ORDER_REJECTED` under that order's id), no answer within 2 seconds, or a failed socket
  write gives "Modify failed". The 2-second timeout is about 60 times the worst cancel round
  trip measured with the bots running (about 33 ms). A plain cancel from the blotter while a
  modify is waiting cancels the modify too. `ORDER_REJECTED` now changes only an order that was
  never accepted.

- **The Executions tab measures how well your orders executed.** The blotter panel switches
  between Orders and Executions. For every order of yours with a fill: average price, filled
  share, cost against the arrival mid and against the session VWAP after the last fill (bps,
  positive is cost for either side, red; negative is improvement, green), spread paid on
  aggressive fills (1.00 is the full half-spread, 0 the mid, negative an improvement), and the
  passive share, with a pinned ALL row of weighted averages (the bps metrics by filled
  quantity, spread paid by aggressive quantity, since it measures only the shares an order
  took). The arrival is stamped at
  submit from the book the terminal was showing; a repriced order keeps its original's arrival,
  so a reprice cannot hide drift. Everything is integer units and BigInt, converted only for
  display. Metrics start when the tab connects, like the session stats.

- **Side panel session stats are connect-anchored, and are not bounded by the tape cap the
  line chart is.** The Charts page's side panel shows session high, session low, session
  VWAP, trade count, and the last print (price and size). High, low, VWAP and the count are
  accumulated in the reducer
  on each fill, never folded from the trade tape, precisely because the tape is capped at
  200: a tape-derived high would silently mean "high of the last 200 prints" and would fall
  as old prints aged out. They are connect-anchored, meaning they accumulate from the moment
  this browser session connected rather than from the true venue session open, so connecting
  mid-session undercounts them. Bars and VWAP are connect-anchored in exactly the same way:
  there is no backfill, so the chart starts when the tab connects. That is the same honest caveat already carried for
  session volume and the first-trade anchor, and it has the same clean fix: the engine
  publishing session stats, or a snapshot on connect, which is a server change. They survive
  navigation, because the socket and reducer sit above the router, and they survive a
  reconnect blip, because the connection branch changes only the connection status and
  keeps the book, the bars and every aggregate. A full page reload starts a fresh session and resets them. The ticket below the
  stats is the same `OrderEntry` component and the same submit path as the Trading page; only
  its density differs, and that is CSS.

### Book Reader at L3

The Book Reader's Depth setting is L1, L2 or L3 (`hpse.v1.bookReader.level`, default L2;
stored L1 and L2 stay valid), on the panel gear and in the main Settings view under
Trading › Book Reader, as one three-segment toggle.

- **Protocol layer** (`protocol/messages.ts`, `protocol/encode.ts`). L3 frames are their own
  union, `L3ServerFrame`, with their own parser. `parseInboundFrame` does one JSON parse per
  message and routes to either parser, so an L3 frame never reaches the main reducer (whose
  FRAME case would otherwise treat it as EXEC). The two client frames have their own
  serializer, outside `ClientFrame`.
- **Reducer** (`state/l3.ts`, pure, its own state beside `AppState`, never persisted). The
  book is levels per side, best first, each level its orders in queue order and a total;
  an event finds its level by binary search, and untouched levels keep their identity. An
  unknown ref, a duplicate ADD, an underflow or a DELETE whose qty differs from the resting
  qty resyncs. Phases: OFF, AWAITING_SNAPSHOT (events buffered, cap 4,096, then discarded at
  or below the snapshot's seq), LIVE (strict: seq last + 1 applies, a gap or a seq going
  backwards resyncs), RETRY_WAIT (after `L3_REJECTED INTERVAL`, for `retryAfterMs`),
  UNAVAILABLE and DISCONNECTED. A resync is a resubscribe with an empty book and a counted
  reason. The snapshot deadline is 10 s, because the venue's access limits can drop a
  subscribe with no answer. The date roll forces nothing. The reducer never sends: it exposes
  an outbox, a deadline and a retry time, and `nowMs` is passed in.
- **The in-flight rule.** At most one SUBSCRIBE is ever in flight. A toggle, a resync or a
  retry while one is out queues the next. A snapshot or any `L3_REJECTED` is the in-flight
  subscribe's answer; if an UNSUBSCRIBE was sent after it, that answer is discarded and the
  queued SUBSCRIBE goes out. Without this, an `INTERVAL` reject (written by the venue's
  worker thread) could arrive before the stale snapshot (written by its L3 thread) and be
  taken as the answer, leaving a book that looks live but never updates. A connection drop
  clears the in-flight state.
- **Driver** (`state/l3Driver.ts`, at the socket edge in `useOrderBook`). It steps the
  reducer, writes the outbox straight to the socket and acknowledges it at once, keeps one
  timer for the deadline and the retry, and publishes to React at most once per animation
  frame. Intent is ref-counted, and a release to zero is deferred by a microtask, so
  StrictMode's mount, unmount, mount sends one SUBSCRIBE, not three frames that the venue's
  2 s subscribe interval would reject. It keeps the last LIVE book for DISCONNECTED and
  forgets it on OFF and UNAVAILABLE. Socket open and close reach it as connection up and down.
- **View** (`DepthLadder.tsx`, pure `l3View.ts`). One row per level in the L2 row box, so
  `BookScroll`'s following, anchoring, windowing and Back to mid run unchanged: PRICE, ORDERS
  (size cells in queue order, the first nearest the price; `+N` when they do not fit, with a
  tooltip of at most 50 orders, then "and N more"), SIZE (the level total, equal to L2's SIZE
  at that price). Hovering a cell shows its size, "Queue k of n" and the size ahead. Your
  own open and partially filled orders are outlined in the focus colour, matched by the `ref`
  from their `ORDER_ACCEPTED`. Choosing L3 subscribes; L1, L2 or leaving the page
  unsubscribes. While L3 is not LIVE the rows fall back to the live L2 book with "L3 syncing"
  or "L3 unavailable" beside the title; while disconnected the last LIVE L3 book stays,
  dimmed, with "L3 offline". After a network drop it recovers on its own.
- **BOOK and L3 are separate paths.** A BOOK can arrive before the L3 events of its own
  command. The view never mixes them: the spread, mid and last bar still come from BOOK, and
  the L3 rows only from the L3 book.
- **Own orders do not survive a reload.** `myOrders` lives in memory and nothing rebuilds
  open orders on load, so after a page reload there are no own refs and no outlines (and the
  blotter is empty) until you place new orders. A reconnect keeps them.

---

## Manual end-to-end checklist

Run against the live backend (`Main` on `:8080`) with the frontend on `:5173`. This is the
Phase 5 acceptance gate. (The pure-logic and component-render suites should already be green
as a precondition; they cover the reducer and rendering, but the round-trip below is what
closes the phase. The Phase 7 acceptance run, covering the FIX inspector and the depth curve,
is tracked separately in `Build_Guide_Phase7.md`.)

1. **Start both.** Backend up on `:8080`, `npm run dev` up on `:5173`, browser open on
   `http://localhost:5173`.
2. **Connect.** The connection badge shows **Live**.
3. **Place a resting order** — e.g. `BUY 10 @ 150.00`.
    - Depth ladder populates with a bid level `150.00 × 10`.
    - Open Orders shows a row: your `clOrdId`, `BUY`, `150.00`, remaining `10`, status
      **OPEN** (from `ORDER_ACCEPTED`, `orderId == clOrdId`).
4. **Cross it** — e.g. `SELL 4 @ 150.00`.
    - Trade tape shows a fill (`4 @ 150.00`).
    - Depth ladder bid reduces `10 → 6`.
    - The aggressor's EXEC status is reflected; the resting row's remaining follows the book.
5. **Confirm out-of-order handling holds.** The visible book always matches the latest **BOOK**
   frame — never reconstructed from EXEC ordering. (Watch the console: a BOOK may land before
   its own EXEC; the ladder stays correct regardless.)
6. **Cancel the resting order** — Cancel the `BUY` row.
    - Row closes on `ORDER_CANCELLED` (`orderId == origClOrdId`).
    - Depth ladder empties that level (`bestBid → —`).
7. **Malformed input is blocked locally.** Try `150.255` (>2 decimals) or qty `0` — the order
   is rejected in the UI with a visible reason and **no frame is sent** (nothing appears in
   Open Orders, nothing on the server).
8. **Disconnect / reconnect.** Stop the backend, then restart it.
    - Badge transitions to **Reconnecting**, then back to **Live** when the server returns.
    - The ladder stays on screen, dimmed as stale, while disconnected; on reconnect the venue
      sends its cached BOOK at once and the ladder is live again with no order needed.

If every step behaves as above, the round-trip is proven end to end and Phase 5 is complete.

---

## Known limitations

- **No per-passive EXEC from the server.** The engine reports one fill event per trade, naming
  both sides; only the aggressor gets its own EXEC, so the passive side's remaining quantity is
  never reported. The blotter derives it client-side by matching `passiveOrderId` (P7-8), a
  documented local derivation, not a server value.
- **Timestamp anchor drift.** `timestamp` is epoch nanoseconds from a clock anchored once at
  startup, so it does not track wall-clock adjustments (NTP) made afterward; its absolute value
  can drift from true wall-clock over a long session. Relative ordering and inter-event deltas
  stay exact.
- **No reject feedback path.** Malformed input is guarded client-side; the server silently
  drops bad frames.
- **The ignition price follows the venue's session symbol.** The venue fetches the open for
  its `SESSION_SYMBOL` (default `ASML`), and the header's `SYMBOL` should be kept in step with
  it. The credentials live only in the venue's environment, so a static build works as well as
  `npm run dev`.
- **Line mode is capped at the last 200 prints; candles at 500 bars per size.** Line mode
  plots the capped reducer tape, so on a long session it and the side panel's (uncapped)
  high and low can legitimately disagree. Candle mode reads the bars slice, which is
  independent of the tape and holds 500 closed bars per size, which bounds how far a pan
  can go back.
- **The heatmap holds 10 minutes and up to 100 levels a side.** Older columns drop off. A side
  with at least `min(maxLevels, 100)` levels (cut by the venue at its cap or by the heatmap at
  100) shows `beyond depth` past its deepest level, and levels more than 200 ticks from the mid
  are not kept.
- **No bar backfill.** Bars and VWAP start when the tab connects. The Phase 15 RESEND
  replay is the future route to backfilling them and is not wired into the terminal.
- **Session stats are connect-anchored.** High, low, trade count, volume and the first-trade
  anchor all accumulate from when this browser session connected, not from the venue's
  session open, so a mid-session connect undercounts them. A reconnect blip preserves them; a
  reload does not.
- **Single instrument, no session management, no auth, no persistence** — all out of scope for
  this practice build.

---

## Project layout

```
app/frontend/
├── index.html
├── package.json
├── tsconfig.json                 # app TS config
├── tsconfig.node.json            # Vite / node-side TS config
├── vite.config.ts                # dev server, venue proxy, vitest config
├── .env                          # comments only by default; safe to commit
├── .env.local                    # local overrides, never committed (the bots read Alpaca keys here until P16-5)
├── src/
│   ├── main.tsx                  # createRoot + BrowserRouter
│   ├── App.tsx                   # composition root: socket, header strip, navbar, routes
│   ├── format.ts                 # units of $0.0001 <-> dollars, qty, clock, midpoint (render/parse edge)
│   ├── depth.ts                  # pure depth ladder + depth curve maths
│   ├── bookScroll.ts             # pure Book Reader scroll arithmetic: follow, anchor, Back to mid (P21-2)
│   ├── bookWindow.ts             # pure Book Reader row windowing (P22-6)
│   ├── l3View.ts                 # pure Book Reader L3 rows: cell fit, tooltips, own refs, states (P23-4)
│   ├── priceSeries.ts            # pure price-series domain and axis maths for the chart (P12)
│   ├── bars.ts                   # pure clock-aligned OHLCV bar fold and VWAP arithmetic (P17)
│   ├── candleView.ts             # pure candle slots, domain, ticks, hit test, VWAP tag (P17)
│   ├── chartSettings.ts          # per-surface chart type, bar size, indicators (P17)
│   ├── chartColors.ts            # palette, candle colours, wicks, recent picks (Charts follow-up)
│   ├── chartViewport.ts          # pure wheel zoom and drag pan maths (Charts follow-up)
│   ├── footprint.ts              # pure footprint rows, imbalance and slot range (P19-5)
│   ├── indicatorParams.ts        # pure indicator parameter cleaning, parse and format (P19-7)
│   ├── ownExecutions.ts          # own fills and working orders for the chart (P18-1)
│   ├── chartOverlays.ts          # pure fill markers, order lines, bid/ask steps (P18)
│   ├── prices.ts                 # TICK_PX, the drag snap and the venue mid (P18-4)
│   ├── repriceGesture.ts         # pure drag-to-reprice gesture (P18-4)
│   ├── reprice.ts                # pure reprice sequence: cancel, wait, new (P18-5)
│   ├── quotes.ts                 # best-quote history, raw and bucketed (P18-6)
│   ├── arrival.ts                # the market at submit (P18-8)
│   ├── executionQuality.ts       # pure execution quality metrics and summary (P18-9)
│   ├── timeTicks.ts              # pure clock tick steps and axis labels (Charts follow-up)
│   ├── menuPlacement.ts          # pure placement of the white pick-list (Charts follow-up)
│   ├── heatmap/
│   │   ├── depthRing.ts          # pure depth history ring: columns, breaks, late frames (P20-1)
│   │   ├── depthRecorder.ts      # the session's recorder at the socket edge (P20-1)
│   │   ├── ramp.ts               # the heat ramp and its lookup table (P20-2)
│   │   ├── layout.ts             # pure grid, domain, intensity, clip and blits (P20-2)
│   │   ├── renderer.ts           # canvas renderer over a ring-addressed data image (P20-3)
│   │   ├── overlay.ts            # trade bubbles and quote lines (P20-4)
│   │   ├── heatmapSettings.ts    # Contrast and Trades (P20-5)
│   │   └── perfStats.ts          # dev-only paint, long task and commit timings (P20-6)
│   ├── indicators/
│   │   ├── registry.ts           # indicator descriptors, params and pane caps (P17, P19)
│   │   ├── layoutPanes.ts        # pure price-area and lower-pane layout (P17)
│   │   ├── volumeProfile.ts      # pure POC, value area and profile rows (P19-3)
│   │   ├── cvd.ts                # pure CVD vertices and scale (P19-4)
│   │   ├── movingAverages.ts     # pure SMA and EMA, memoised on the series (P19-8)
│   │   └── bollinger.ts          # pure Bollinger bands (P19-9)
│   ├── sessionStats.ts           # pure session-stat display strings for the panel (P13, P17)
│   ├── pages/
│   │   ├── TradingPage.tsx       # depth, tape, ticket, blotter, FIX inspector
│   │   └── ChartsPage.tsx        # chart region + side-panel region (/charts)
│   ├── components/
│   │   ├── Header.tsx            # persistent instrument strip + deriveHeader
│   │   ├── Navbar.tsx            # Trading / Charts NavLinks
│   │   ├── ConnectionBadge.tsx
│   │   ├── DepthLadder.tsx
│   │   ├── DepthCurve.tsx
│   │   ├── TradeTape.tsx
│   │   ├── OrderEntry.tsx        # the ticket; mounted by both pages
│   │   ├── OpenOrders.tsx
│   │   ├── CancelTicket.tsx
│   │   ├── FixInspector.tsx
│   │   ├── PriceChart.tsx        # candles, line, footprint or heatmap; composes the layers (P12, P17, P19, P20)
│   │   ├── HeatmapLayer.tsx      # the heatmap canvas and its paint scheduling (P20-3)
│   │   ├── ChartBand.tsx         # the chart's header toolbar (Charts follow-up)
│   │   ├── ChartSettingsPopup.tsx # the chart's settings view: centred folder tree (P17)
│   │   ├── ColorPalette.tsx      # colour chip rows and the palette popup
│   │   ├── IndicatorRows.tsx     # indicator toggles shared by the gear and the band
│   │   ├── FieldMenu.tsx         # the one standard dropdown (§11.5)
│   │   ├── PriceChartOverlay.tsx # the floating chart window on the Trading page
│   │   ├── ModifyOrderPopup.tsx  # the drag-to-reprice confirmation (P18-4)
│   │   ├── ExecutionsTable.tsx   # the blotter's Executions tab (P18-10)
│   │   ├── VolumeProfileLayer.tsx # the volume profile overlay (P19-3)
│   │   ├── CvdPane.tsx           # the CVD lower pane (P19-4)
│   │   ├── FootprintLayer.tsx    # footprint columns (P19-6)
│   │   ├── MovingAverageLayer.tsx # SMA and EMA lines (P19-8)
│   │   ├── BollingerLayer.tsx    # Bollinger bands (P19-9)
│   │   └── SessionStats.tsx      # session block, five rows with VWAP (P13, P17)
│   ├── protocol/
│   │   ├── messages.ts           # the one place raw frames are narrowed
│   │   ├── encode.ts             # NEW / CANCEL builders + nextClOrdId
│   │   └── fix.ts                # FIX tag-value helpers for the inspector
│   ├── settings/
│   │   ├── registry.ts           # every persisted setting: key, folder, control, default, validator
│   │   ├── persist.ts            # the one storage module: keys, validation, retired keys
│   │   ├── usePersistentSetting.ts # the one settings hook
│   │   ├── panelSettings.ts      # panel setting types and options (Book Reader Depth among them)
│   │   └── ...                   # appearance, theme, folder trees, the settings-view slot
│   ├── state/
│   │   ├── reducer.ts            # pure reducer, AppState, session aggregates
│   │   ├── l3.ts                 # pure L3 reducer, book and selectors (P23-3)
│   │   ├── l3Driver.ts           # the L3 reducer at the socket edge: send, timer, rAF publish (P23-5)
│   │   ├── useOrderBook.ts       # socket lifecycle, capped-backoff reconnect
│   │   ├── useRepriceTimer.ts    # the reprice timeout at the component edge (P18-5)
│   │   └── useIgnitionPrice.ts   # market-open fetch from /market/ignition (P11, P16-3)
│   ├── market/
│   │   ├── ignitionClient.ts     # fetch of /market/ignition, never throws
│   │   └── ignition.ts           # pure body parser and retry rule
│   └── styles/
│       └── terminal.css          # the whole theme: base layer + slate retheme layer
└── test/                         # flat; see the naming convention below
```

Two conventions to know before adding to this tree:

- **Pure logic sits beside the component that consumes it, not inside it.** `depth.ts`,
  `priceSeries.ts`, `bars.ts`, `candleView.ts` and `sessionStats.ts` are plain modules at the `src/` root, each unit
  tested without a DOM, each paired with a component that owns only the markup and the
  scales. New derivations follow that split.
- **Tests are flat and named by kind.** `vite.config.ts` includes `test/**/*.test.{ts,tsx}`
  on a jsdom environment. Pure-logic suites are `X.test.ts`; component renders are
  `X.render.test.tsx` and wire `afterEach(cleanup)` explicitly, because the project
  deliberately does not enable Vitest globals.
