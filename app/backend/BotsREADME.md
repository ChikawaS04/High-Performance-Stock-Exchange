# The bots

Five simulated participants that keep the venue's book populated and its price moving: a market
maker and four takers. They live in `src/main/java/participant/` and start from
`participant.ParticipantSimMain`. This file covers how they quote and trade, their settings, how
production values reach the server, and the soak harness that measures them. The venue itself is in
the root [`README.md`](../../README.md); operations are in [`deploy/README.md`](../../deploy/README.md).

## Contents

- [What they are](#what-they-are)
- [Running them](#running-them)
- [Shared machinery](#shared-machinery)
- [The market maker](#the-market-maker)
- [The takers](#the-takers)
- [Settings](#settings)
- [Production values and the server](#production-values-and-the-server)
- [The soak harness](#the-soak-harness)

## What they are

The bots are **ordinary external participants** (Phase 22 D10). Each connects over the public
WebSocket `/ws`, sends the same NEW and CANCEL frames any client can send, and learns its own fills
only from the public EXEC frames. Nothing in the venue knows they are bots: no private endpoint, no
special order flag, no venue-side special case. In production their fixed address is exempt from the
public access limits (P16-9), and that is the only difference. An outside market maker could do
everything the maker does on the same footing.

| Bot | Name in `BOTS_ENABLED` | Role |
|-----|------|------|
| Market maker | `maker` | Rests a two-sided ladder around a fair value; supplies about 90% of resting size |
| Trend follower | `trend` | Sends small IOCs in the direction of a fast and slow trade EMA crossover |
| Mean reversion | `revert` | Fades moves away from the open with a resting order inside the touch |
| Noise trader | `noise` | Random small orders, mostly passive, with some cancels |
| Institutional | `inst` | Works large parent orders as an iceberg at the touch plus IOC catch-up clips |

Each bot has its own connection, its own risk gate and its own random stream split from one seed
(`BOTS_SEED`; blank means a fresh seed per start), so one seed replays the same decisions against the
same market.

## Running them

- **Locally:** the IntelliJ run configuration **Bots** (`.run/Bots.run.xml`, main class
  `participant.ParticipantSimMain`, working directory `app/backend`, the Agrona flag). By default
  they connect to `http://localhost:8080`; set `BOTS_VENUE_URL` for another port.
- **Production:** the `bots` service in `deploy/compose.yaml`, the same image as the exchange, at the
  fixed address `BOTS_IPV4`, with its settings from the server's `credo.env`.

**The open price.** At start-up and at every session open the bots read the open from the venue's
`GET /market/ignition`. When the venue has no Alpaca keys that route answers 404, and only then the
bots use `BOTS_OPEN_PX` (dollars, for example `1000.00`); with both missing they refuse to start. Run
locally without Alpaca keys, set `BOTS_OPEN_PX`.

**STATUS.** Every `BOTS_STATUS_INTERVAL_MS` (a minute; 0 turns it off) each bot logs one `STATUS` line:
position, open orders, gate refusals (`refused`), venue rejects (`venueRefused`) and reconnects. They
are the quickest health check on a live server.

**Reconnects.** A bot that loses its connection reconnects with back-off, sends `RESEND` from the last
sequence it applied, and carries on. EXEC and SESSION frames share one sequence, and the bots track
both, so a session close and open at midnight New York time is not a gap for them.

## Shared machinery

- **`BotSettings`.** Resolves each setting from a command-line flag (a fixed list: `port`,
  `venueUrl`, `symbol`, `openPx`, `duration`, `seed`, `speed`, `bots`, `tickMs`, `csv`), then the
  environment, then the default. The tuning keys have no flag: environment, then default. A malformed
  or out-of-range value refuses start-up and names the key. Every tuning default equals the
  production value (Phase 22 D5), so a local run quotes what the live site quotes; only the
  deployment wiring differs (`BOTS_VENUE_URL`, `BOTS_CSV`, `BOTS_IPV4`, `BOTS_JAVA_OPTS`,
  `BOTS_MEM_LIMIT`).
- **`RiskGate`**, one per bot, checks every order before it is sent: the size cap
  (`BOTS_MAX_ORDER_QTY`), the open-order cap for GTC orders (`BOTS_MAX_OPEN_ORDERS`), a price band of
  `BOTS_BAND_PERCENT` around the open, and the bot's maximum position. For the position check,
  working quantity on the same side counts as if already filled, and an order that reduces the
  position always passes.
- **The cancel-pending rule (P22-2).** An order whose cancel has been sent but not confirmed keeps
  counting toward working quantity for the position check until the venue confirms the cancel, or a
  fill or reject removes it. It frees its open-order slot at once. An unconfirmed cancel is still live
  at the venue and can still fill, so a hard limit that an ordinary race could break would not be a
  hard limit. Every bot uses this rule.
- **`OpenPriceSource` and `AnchorRefresh`.** Read the open as above; the maker and the revert bot
  re-read it at each session open, so their anchors follow the new day.
- **`SeqTracker`.** Gap-fills EXEC and SESSION through `RESEND`.

The bots read only the best bid and best ask from BOOK, never the levels; positions come only from
EXEC fills.

## The market maker

`MarketMakerStrategy`, with its pure parts in `MakerFairValue`, `MakerInventory` and `LadderDiff`.

**Fair value (P22-2).** The centre blends the open (the anchor) and the last on-tick trade:

```
fair = last + clamp((anchor - last) x weight%, -maxPull, +maxPull) ticks
```

with `BOTS_MAKER_FAIR_ANCHOR_WEIGHT_PCT` (25) and `BOTS_MAKER_ANCHOR_MAX_PULL_TICKS` (5). Integer
arithmetic in whole ticks, so the result is always on the tick and nothing rounds a price. The bound
keeps quotes near the market; the pull is the force that brings the price back toward the open.

**Price skew.** Both quotes shift against inventory by one tick per `BOTS_MAKER_SKEW_CLIP` shares (400),
at most `BOTS_MAKER_MAX_SKEW_TICKS` (8): a long maker lowers both its bid and its ask, so it sells
more and buys less. The skew is the knob that trades drift for movement: a weaker skew (600 / 5)
froze the price, a stronger one (300 / 10) let it drift past 2% (P22-4 tuning).

**Size skew and the soft limit.** The side that would add inventory (the bid when long, the ask when
short) is quoted at a percentage of the ladder's size:

- below the soft limit (`BOTS_MAKER_SOFT_LIMIT_PCT`, 30% of `BOTS_MAKER_MAX_POSITION` 17,000, so 5,100
  shares) the shrink grows linearly from 0 at flat to `BOTS_MAKER_SIZE_SKEW_PCT` (50%) at the soft
  limit;
- above it the shrink grows faster, from 50% to 100% at the hard limit;
- the reducing side is always full size;
- every level keeps at least one lot (100 shares), so the maker never pulls a side by itself. At the
  hard limit the gate refuses the adding side; that stays the backstop.

**Nearest-lot rounding (P22-6).** Each scaled level size is rounded to the nearest whole lot (a half
lot rounds up), never below one lot. Rounding down would cut every flat outer level by a lot the moment
the position left flat and size them all back on the way home: about 84 cancels and 84 posts per
crossing of flat. With nearest-lot rounding the adding side changes in steps, and the whole adding side
fits under the limit up to a position of about 12,500.

**The ladder (P22-6).** `BOTS_MAKER_LEVELS` (45) levels a side. Level sizes grow 100, 200, 300 and then
stay at `BOTS_MAKER_LEVEL_MAX_QTY` (300), so a full side is 13,200 shares. The inner three levels are
the tuned touch from P22-4; the flat outer run keeps its orders through a recentre (the prices shift
onto orders of the same size), so a 2-tick move costs about 8 cancels and 8 posts. Levels sit at
`half + i` ticks from the centre, where `half` is `BOTS_MAKER_HALF_SPREAD_TICKS` (2) plus a volatility
term. `BOTS_MAKER_LEVEL_MAX_QTY` must be at least 100 and a multiple of 100. Start-up fails, naming
both values, if `2 x levels + 2` is more than `BOTS_MAX_OPEN_ORDERS` (100).

Because working quantity counts as filled, position plus resting quantity on the adding side does not
change when a level fills. From flat, a one-way sweep cannot take the maker past one ladder side
without new posts, which are smaller and priced away. The ladder side, not the limit, is the practical
bound: the largest position seen in the P22-6 soaks was 5,650 against a limit of 17,000.

**Requote by difference (P22-2).** The maker never cancels everything and reposts. `LadderDiff`
compares the wanted ladder with the orders resting and cancels and posts only the levels that changed.
A resting order matches a level when side and price are equal and its remaining size is within half a
lot; the oldest order per level is kept, for queue priority. Every post is checked against an exact
simulation of the gate, including cancels still pending. The maker requotes when the centre moves by
`BOTS_MAKER_REQUOTE_MOVE_TICKS` (2), on a cadence (`BOTS_MAKER_REQUOTE_INTERVAL_MS`, 10 s), when the
spread widens, or when its sizes change, never more often than `BOTS_MAKER_MIN_REQUOTE_GAP_MS`
(1,000 ms) apart.

**Refill and release on confirmation (P22-2, P22-4).** Two exceptions go out inside the minimum gap:

- **Refill:** when one side of the maker's own quote is empty, it is posted on the next tick.
- **Release on confirmation:** posts held back only because their cancels were still pending go out
  on the first tick after the venue confirms those cancels, provided the quoted centre and half spread
  have not changed.

## The takers

**Trend (`TrendFollowerStrategy`).** EMAs of 8 and 40 trades decide a regime (up, down or flat); in a
regime it sends `BOTS_TREND_QTY` (50) shares as an IOC two ticks through the touch, every
`BOTS_TREND_MIN_INTERVAL_MS` to `BOTS_TREND_MAX_INTERVAL_MS` (3 to 6 s). In a flat regime it unwinds.
**Lean (P22-3):** above `BOTS_TREND_LEAN_START_PCT` (50%) of `BOTS_TREND_MAX_POSITION` (1,500), an
action that would add is replaced by a reducing clip with a probability that grows linearly from 0 at
the start to 1 at the limit; if the adding order would be refused, it always reduces. Below the start,
its random stream is unchanged.

**Revert (`MeanReversionStrategy`, with `RevertSignal`).** Fair value is the open:
`open + w x (EMA - open)` with `BOTS_REVERT_EMA_WEIGHT_PCT` w = 0, so it pulls back toward the open
however far the market has drifted. At 6 or more ticks from fair it fades with a resting GTC one tick
inside the touch, 100 shares per 6 ticks of distance up to `BOTS_REVERT_MAX_STEP_QTY` (400), requoted
every `BOTS_REVERT_REQUOTE_INTERVAL_MS` (8 s). Three rules keep it from getting stuck (P22-3):

- **Hold:** a fade is cut so fill plus working never pass the hold level, `BOTS_REVERT_HOLD_PCT` (80%)
  of `BOTS_REVERT_MAX_POSITION` (2,000).
- **EXIT:** after `BOTS_REVERT_HOLD_MS` (120 s) at the hold level it enters EXIT and rests one reducing
  GTC at its own touch until the position is back to half its limit. While in EXIT nothing goes out on
  the adding side.
- **Take:** at `BOTS_REVERT_TAKE_TICKS` (18) or more ticks from fair it also sends one IOC fade at the
  opposite best per requote interval, capped to the hold level.

A replacement order is sent only if it passes the gate after its cancel; otherwise the cancel goes
alone and the replacement follows the confirmation.

**Noise (`NoiseTraderStrategy`).** Poisson arrivals with mean `BOTS_NOISE_MEAN_ARRIVAL_MS` (1.2 s),
10 to 100 shares, 60% passive, 15% cancels; its side leans `0.5 - 0.4 x position / limit` toward
flattening, with `BOTS_NOISE_MAX_POSITION` (1,000). Unchanged in Phase 22.

**Inst (`InstitutionalStrategy`).** Campaigns of `BOTS_INST_MIN_PARENT` to `BOTS_INST_MAX_PARENT`
(2,000 to 6,000) shares, worked as one GTC iceberg at the touch (display 200) plus IOC catch-up clips.
It is the main directional flow in the market. **Lean (P22-3):** a new campaign reduces the position
with probability 50% at or below `BOTS_INST_LEAN_START_PCT` (50%) of `BOTS_INST_MAX_POSITION` (6,000),
rising linearly to `BOTS_INST_LEAN_MAX_PCT` (95%) ten points higher. **Campaign cap:** a parent is cut
so the position can never pass the limit minus one display clip (200), on either side.

## Settings

Every `BOTS_*` key in `deploy/credo.env.example`, with its production value. **This table must match
that file exactly;** the code default of every tuning key equals the production value. Blank means
unset. Keys marked P22 were added in Phase 22.

| Key | Production | Added | Meaning |
|-----|------------|-------|---------|
| `BOTS_IPV4` | `172.30.0.10` | | the bots' fixed container address (Compose only), exempt from the public limits |
| `BOTS_MEM_LIMIT` | `512m` | | the container's memory limit (Compose only) |
| `BOTS_JAVA_OPTS` | `-Xms128m -Xmx256m -XX:+ExitOnOutOfMemoryError` | | the bots' JVM options (Compose only) |
| `BOTS_VENUE_URL` | `http://exchange:8080` | | the venue; locally `http://localhost:8080` by default |
| `BOTS_SYMBOL` | `ASML` | | the instrument |
| `BOTS_OPEN_PX` | (blank) | | open price in dollars, used only when `/market/ignition` answers 404 |
| `BOTS_ENABLED` | `maker,trend,revert,noise,inst` | | which bots run |
| `BOTS_SEED` | (blank) | | random seed; blank is a fresh seed per start |
| `BOTS_SPEED` | `1.0` | | time scale for every interval |
| `BOTS_TICK_MS` | `250` | | how often each bot evaluates |
| `BOTS_CSV` | `none` | | price-path CSV output, or `none` |
| `BOTS_STATUS_INTERVAL_MS` | `60000` | | STATUS line interval; 0 is off |
| `BOTS_BAND_PERCENT` | `20` | | the gate's price band around the open |
| `BOTS_MAX_ORDER_QTY` | `6000` | | the gate's largest order, every bot |
| `BOTS_MAX_OPEN_ORDERS` | `100` | | the gate's open GTC order cap, every bot; at least 2 x maker levels + 2 |
| `BOTS_MAKER_LEVELS` | `45` | | ladder levels a side |
| `BOTS_MAKER_LEVEL_MAX_QTY` | `300` | P22 | largest ladder level; at least 100, a multiple of 100 |
| `BOTS_MAKER_HALF_SPREAD_TICKS` | `2` | | base half spread |
| `BOTS_MAKER_REQUOTE_MOVE_TICKS` | `2` | | centre move that triggers a requote |
| `BOTS_MAKER_REQUOTE_INTERVAL_MS` | `10000` | | requote cadence |
| `BOTS_MAKER_MIN_REQUOTE_GAP_MS` | `1000` | | minimum gap between requotes |
| `BOTS_MAKER_MAX_POSITION` | `17000` | | the maker's hard limit |
| `BOTS_MAKER_SKEW_CLIP` | `400` | | shares per tick of price skew |
| `BOTS_MAKER_MAX_SKEW_TICKS` | `8` | | price skew bound |
| `BOTS_MAKER_ANCHOR_MAX_PULL_TICKS` | `5` | | fair value's pull bound |
| `BOTS_MAKER_FAIR_ANCHOR_WEIGHT_PCT` | `25` | P22 | the open's weight in fair value |
| `BOTS_MAKER_SOFT_LIMIT_PCT` | `30` | P22 | soft limit, percent of the hard limit |
| `BOTS_MAKER_SIZE_SKEW_PCT` | `50` | P22 | adding side's shrink at the soft limit |
| `BOTS_TREND_QTY` | `50` | | trend clip size |
| `BOTS_TREND_MIN_INTERVAL_MS` | `3000` | | trend's shortest interval |
| `BOTS_TREND_MAX_INTERVAL_MS` | `6000` | | trend's longest interval |
| `BOTS_TREND_MAX_POSITION` | `1500` | | trend's limit |
| `BOTS_TREND_LEAN_START_PCT` | `50` | P22 | trend leans above this percent of its limit; 100 is off |
| `BOTS_REVERT_REQUOTE_INTERVAL_MS` | `8000` | | revert's requote interval |
| `BOTS_REVERT_MAX_POSITION` | `2000` | | revert's limit |
| `BOTS_REVERT_EMA_WEIGHT_PCT` | `0` | P22 | EMA's weight in revert's fair value; 0 is the open |
| `BOTS_REVERT_HOLD_PCT` | `80` | P22 | hold level, percent of the limit |
| `BOTS_REVERT_HOLD_MS` | `120000` | P22 | time at the hold level before EXIT |
| `BOTS_REVERT_TAKE_TICKS` | `18` | P22 | distance from fair for an IOC take |
| `BOTS_REVERT_MAX_STEP_QTY` | `400` | P22 | largest fade |
| `BOTS_NOISE_MEAN_ARRIVAL_MS` | `1200` | | noise's mean arrival interval |
| `BOTS_NOISE_MAX_POSITION` | `1000` | | noise's limit |
| `BOTS_INST_MIN_PARENT` | `2000` | | smallest campaign |
| `BOTS_INST_MAX_PARENT` | `6000` | | largest campaign |
| `BOTS_INST_MAX_POSITION` | `6000` | | inst's limit |
| `BOTS_INST_LEAN_START_PCT` | `50` | P22 | inst's lean start, percent of its limit |
| `BOTS_INST_LEAN_MAX_PCT` | `95` | P22 | inst's reducing probability ten points above the start |
| `BOTS_REJECT_BACKOFF_MAX_MS` | `30000` | | longest back-off after venue rejects |

**Retired in Phase 22:** `BOTS_MAKER_ANCHOR_PULL_DIVISOR` (P22-2), replaced by
`BOTS_MAKER_FAIR_ANCHOR_WEIGHT_PCT`. The code no longer reads it.

**The venue's book depth.** `BOOK_DEPTH_LEVELS` (production `60`) is an exchange setting, not a bot
setting: the levels a side each BOOK frame carries. The maker quotes its 45 levels whatever it is; a
deeper book is only cut for display. See the root README.

## Production values and the server

Production bot values live in the server's `credo.env` (`/opt/credo/credo.env`), not in the repo.
`deploy.sh` writes only `IMAGE_TAG` there. A new `BOTS_*` key therefore has three copy points:

1. `BotSettings` (the key and its default);
2. `deploy/credo.env.example` (the documented production value);
3. `deploy/compose.yaml`, `bots.environment` (the explicit list the container receives).

`check_env_keys` refuses a deploy when the server's `credo.env` lacks a key of the tag's example, and
only warns about an extra one. So a session that changes production bot values ships, in order: the
`compose.yaml` line and the example, then a server script that sets the values, then `deploy.sh`. Each
Phase 22 step has its script in `deploy/` (`set-p22-2-bots-env.sh`, `set-p22-4-bots-env.sh`,
`set-p22-5-exchange-env.sh`, `set-p22-6-env.sh`, `set-p22-7-bots-env.sh`): run as `david`, a backup
before any change, idempotent, printing only the lines it owns and restarting nothing.
`deploy/print-bots-env.sh` prints the server's `BOTS_*` lines, read only.

## The soak harness

A headless run of the venue and all five bots, measured against fixed targets. It is how every bot
change in Phase 22 was judged. The code is in `src/test/java/soak/` (test tree, not in the image); the
pure metric calculators have unit tests.

**Running it.** From Git Bash, anywhere in the repo:

```bash
app/backend/scripts/soak.sh                                    # seeds 1,1,2,3, 45 minutes each
app/backend/scripts/soak.sh --seeds 1,3 --minutes 30 --label skew-a --set BOTS_MAKER_SKEW_CLIP=600
```

Flags: `--seeds` (comma list), `--minutes` (1 to 240, default 45), `--label`, `--screening`,
`--set KEY=VALUE` (repeatable), `--values` (default `deploy/credo.env.example`), `--out`.

- It builds the backend, then for each seed starts a venue on port **18080** (scratch data and Aeron
  folders, no database, no Alpaca key, `BOOK_DEPTH_LEVELS` at the code default) and the five bots with
  the example's `BOTS_*` values, open fixed at 1000.00, plus a read-only observer on the public feed.
- Seeds run one after another. The script refuses to start while 18080 is in use, and on exit
  (normal, error or Ctrl+C) frees it and stops any bots JVM it left.
- **Nothing else may run meanwhile:** no test suites, no other venue.
- **A run must end before midnight New York time.** At midnight the venue rolls its business date: it
  closes the session and opens the next. The venue does not cancel resting orders at the close: the
  bots cancel their own in `Strategy.onSessionClose()`, which empties the book briefly, and any other
  GTC order carries over into the next date. The observer does not yet
  sequence SESSION frames, so it sees two EXEC sequence gaps and marks the run invalid. Start long
  runs early enough to finish before midnight. (The bots themselves are not affected.)

**Output.** `app/backend/soak-output/<yyyyMMdd-HHmmss>-<label>[-screening]/` (gitignored):

- one folder per run, `run-<n>-seed-<s>/`, with `report.md`, `report.json`, `positions.csv`,
  `book.csv` and the venue and bots logs;
- `summary.md` and `summary.json` across the runs.

A run is **valid** only with no EXEC sequence gap, no dropped observer connection, a STATUS line from
every bot, every bot's position on the public tape equal to its own STATUS position, and 18080 free
at the end. A run shorter than 45 minutes, or given `--screening`, is screening: its verdicts are not
verdicts.

**Targets** (judged over the measurement window, which opens at the first two-sided book):

| # | Target |
|---|--------|
| T1 | The price stays within ±2% of the open for the whole run |
| T2 | Neither side of the book is ever empty for more than 2 s (gaps under 50 ms are counted as flickers, not judged) |
| T3 | The maker never reaches its hard position limit |
| T4 | No taker is pinned for more than 10% of the run (pinned: its smallest order on the adding side could not pass its gate) |
| T5 | The time-weighted median levels on each side are at least 80% of the maker's levels (36 at 45) |
| G1 | The standard deviation of 1-minute returns is at least 3 bp, so a market that never moves cannot pass T1 |

The report also gives drift, range, time both sides were present, levels per side (p5, median, p95),
per-bot pinned time and positions, the maker's share of resting size, trades per minute, maker posts
and cancels per minute, gate refusals, and BOOK frames and bytes per second.

**Reading results.** Three seeds is weak evidence. Seed effects are large (the same values drifted 822
to 2,166 ticks across seeds in the baseline), so compare runs on the same seeds, read only differences
wider than the seed-1 repeat, and report overlapping results as no measurable difference.
