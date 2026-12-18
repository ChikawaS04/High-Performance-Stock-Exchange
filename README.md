# High Performance Stock Exchange

A miniature stock exchange in Java and React. Raw FIX bytes arrive at a gateway, are sequenced and
written to an Aeron Archive journal, and only then reach a single-threaded, deterministic,
price-time priority matching engine. Every execution is journaled too. The venue recovers its exact
state after a crash, runs trading days on a calendar, moves its record into PostgreSQL off the
critical path, clears each day, and serves reports over HTTP. A React terminal connects as a
direct-access participant.

![Java](https://img.shields.io/badge/Java-21%20LTS-orange)
![Build](https://img.shields.io/badge/build-Maven-blue)
![Backend tests](https://img.shields.io/badge/backend%20tests-1%2C245%20passing-brightgreen)
![Frontend tests](https://img.shields.io/badge/frontend%20tests-1%2C299%20passing-brightgreen)
![Journal](https://img.shields.io/badge/journal-Aeron%20Archive-lightgrey)
![Database](https://img.shields.io/badge/database-PostgreSQL%20%2B%20Flyway-336791)
![Bench](https://img.shields.io/badge/benchmarks-JMH%201.37-informational)
![Frontend](https://img.shields.io/badge/frontend-React%2019%20%2B%20Vite-61dafb)

This is the venue side of a market, not the broker side. The system owns the book and produces the
trades. Nothing here routes an order somewhere else, because there is nowhere else: this is where
the order rests and where the fill is born. It is a portfolio project, built to show the skills
that matter in trading-systems engineering: mechanical sympathy, lock-free single-writer pipelines,
journaling and deterministic replay, protocol-level networking, honest measurement and disciplined
scope.

---

## Table of contents

- [What this system is, and is not](#what-this-system-is-and-is-not)
- [Architecture](#architecture)
- [The journal and determinism](#the-journal-and-determinism)
- [Recovery](#recovery)
- [Durability guarantee](#durability-guarantee)
- [Sessions and the calendar](#sessions-and-the-calendar)
- [Startup and graceful shutdown](#startup-and-graceful-shutdown)
- [PostgreSQL](#postgresql)
- [Configuration and running](#configuration-and-running)
- [Deployment](#deployment)
- [Wire protocol](#wire-protocol)
- [/health](#health)
- [/api](#api)
- [/auth](#auth)
- [The participant terminal](#the-participant-terminal)
- [Performance](#performance)
- [Design principles](#design-principles)
- [Technology stack](#technology-stack)
- [Project structure](#project-structure)
- [Building, testing and benchmarking](#building-testing-and-benchmarking)
- [Known limitations](#known-limitations)
- [Roadmap](#roadmap)

---

## What this system is, and is not

**It is an exchange venue.** It accepts member order flow, maintains the central limit order book,
decides which orders trade and at what price, journals every command and every execution, and
publishes the resulting executions and market data. After the trading day it nets each
participant's fills, rolls accounts forward and serves reports.

**It is not an order management system, and not a brokerage.** An OMS manages a client's orders and
routes them to venues. This system is the thing being routed to. The React terminal is a
direct-access participant connected to the venue, in the position a member firm's trading screen
would be.

**What a real exchange has that this deliberately does not:** multiple instruments, member
authentication and per-participant sessions, pre-trade risk and credit checks, auction and halt
states, intraday session hours, fees, and replication to a second machine. These are listed in
[Known limitations](#known-limitations) rather than hidden.

---

## Architecture

One command's path, as built. Every ring and every stream has exactly one producer.

```mermaid
flowchart TD
    WS["WebSocket client<br/>terminal, bots, scripts"] -->|"NEW / CANCEL as JSON"| FH["WebSocketFrameHandler<br/>JSON to FIX bytes"]
    SCHED["SessionScheduler<br/>calendar roll, 1 s tick"] -.->|"SESSION_OPEN / SESSION_CLOSE<br/>handed to the gateway's thread"| GW
    FH --> GW["OrderGateway<br/>FIX parse, receipt timestamp"]
    GW -->|"single producer"| IN["Inbound ring<br/>Disruptor, OrderEvent"]
    IN --> SEQ["Sequencer<br/>inbound seq, SBE encode"]
    SEQ -->|"Aeron IPC stream 1001"| ARC[("Aeron Archive<br/>inbound and outbound recordings")]
    ARC -->|"gated: never past the recorded position (D11)"| AG["Engine agent<br/>decode, seq check"]
    AG --> ME["MatchingEngineHandler and MatchingEngine<br/>single thread, deterministic"]
    ME -->|"single producer"| OUT["Outbound ring<br/>ExecutionEvent"]
    ME -->|"single producer"| SNAP["Snapshot ring<br/>BookSnapshotEvent"]
    ME -->|"single producer"| L3R["L3 ring<br/>L3Event"]
    ME -.->|"at interval, at close, at shutdown"| SS["Snapshot writer<br/>snapshots on disk"]
    OUT --> REC["OutboundRecorder"]
    REC -->|"Aeron IPC stream 1002"| ARC
    OUT --> PUB["WebSocketPublisher<br/>EXEC and SESSION frames"]
    OUT --> TL["TradeLogger"]
    SNAP --> PUB2["WebSocketPublisher<br/>BOOK frames"]
    SNAP --> MDS["MarketDataService"]
    L3R --> L3P["L3Publisher on l3-builder<br/>L3 book, L3 frames to subscribers"]
    ARC -->|"replay stream 1102"| RS["ResendService<br/>RESEND to one channel"]
    ARC -->|"replays 1103 and 1104"| REP["Reporter"]
    REP --> PG[("PostgreSQL")]
    PG --> CLR["Clearing<br/>end of day"]
    CLR --> PG
    PG --> API["/api<br/>2-thread executor"]
    HEALTH["/health"] -.->|"reads seqs and states"| AG
```

**Gateway.** The protocol boundary. JSON frames from the WebSocket become real FIX 4.2 tag-value
bytes (`JsonToFix`) and go through the same `FixParser` an external member would hit, so there is no
back door into the engine. The gateway validates structure, stamps the receipt time from one shared
epoch-nanosecond clock and publishes onto the inbound ring. It is the ring's only producer: the
session scheduler hands session commands to the gateway's thread rather than publishing itself.

**Sequencer.** The inbound ring's only consumer. It gives each command the next inbound seq (1, 2,
3, with no gaps), keeps the journaled timestamp from going backwards, encodes the command with SBE
and offers it to a recorded Aeron IPC stream. On back-pressure it retries the same bytes and never
drops or reorders a command.

**Engine agent.** An Agrona agent on its own thread that polls the inbound stream but never reads a
command the Archive has not yet recorded. It checks every seq is exactly one more than the last,
then drives `MatchingEngineHandler`, which owns the outbound seq, the session state and the
publishing onto the three outbound rings (execution, BOOK and L3); the trade id counter lives in `MatchingEngine`. The engine reads no clock, no database and no other
external state.

**Matching engine.** A `TreeMap<Long, ArrayDeque<Order>>` per side (price-time priority, fills at
the resting order's price), a `HashMap<Long, Order>` for cancels, and two FIFO pools for midpoint
peg orders outside the price map. Time in force is GTC, IOC or FOK (an unfilled IOC or FOK remainder
gets `ORDER_EXPIRED`); icebergs show a tip over a hidden reserve; a midpoint peg executes only at
the exact midpoint of the lit book, so a print can be sub-penny. Prices are `long` units of $0.0001
on a one-cent tick (100 units).

**Outbound side.** The outbound ring feeds the outbound recorder (the only writer of the recorded
outbound stream, fail-stop on error), the WebSocket publisher and the trade logger. The snapshot
ring carries depth (`BOOK_DEPTH_LEVELS` a side, 60 in production) to the publisher and `MarketDataService`. The L3 ring carries every change
to the displayed book (ADD, EXECUTE, DELETE, RESET) to the L3 publisher, which keeps the
market-by-order book on its own thread and serves the clients that subscribe (see
[Wire protocol](#wire-protocol)). Publisher and logger errors are logged and never stall the
engine.

**Off the critical path.** RESEND, the Reporter and clearing each read the Archive recordings or the
database on their own threads. `/api` runs its queries on a dedicated two-thread executor, never on
a Netty event loop. None of them can delay matching.

---

## The journal and determinism

**What is journaled.** Two Aeron IPC streams, both recorded by Aeron Archive inside the exchange
process:

| Stream | Writer | Holds |
|--------|--------|-------|
| 1001, inbound | Sequencer | every command: NEW, CANCEL, SESSION_OPEN, SESSION_CLOSE, each with its inbound seq and timestamp |
| 1002, outbound | Outbound recorder | every execution event, including SESSION_OPENED and SESSION_CLOSED, each with its outbound seq |

Each stream is one continuous recording: the first start begins it and every later start extends
it. Recordings are append-only and never edited. Replay stream ids 1101 (startup recovery), 1102
(RESEND), 1103 and 1104 (the Reporter) are never recorded. Only IPC is used; the venue opens no UDP
port.

**Gating rule (D11).** The engine agent never processes a fragment that ends beyond the Archive's
recorded position for the inbound stream, read from the Archive's recording position counter. No
command is matched before it is in the journal.

**Receipt timestamps.** The journaled timestamp is the gateway's receipt stamp. If it is earlier than
the last journaled one (possible only across a restart), the sequencer uses the last one instead, so
journal timestamps never decrease. Every EXEC and BOOK the engine emits carries the timestamp of the
command that caused it, never a clock reading, so a replay reproduces every event field for field.

**Engine-owned trade id and seq.** The trade id counter lives in the engine and the outbound seq in
the handler's single publish point; both are part of the snapshot, so replay regenerates identical
trade ids and seqs. There is no static id generator. Order ids are the clients' ClOrdIDs; a NEW that
reuses the id of a still-resting order is rejected.

**commandSeq.** Every execution event carries `commandSeq`, the inbound seq of the command that
caused it (journal schema version 1). The Reporter uses it to attribute each event to its order
without re-running the engine. It is not on the WebSocket wire.

---

## Recovery

**Snapshots.** The engine writes a snapshot of its complete state (both books in queue order, both
peg pools, every resting order's fields including iceberg slices, the trade id counter, the outbound
seq, the last inbound seq and its journal position, and the session state) every `SNAPSHOT_INTERVAL`
commands, at session close and at graceful shutdown. The engine thread encodes it between two
commands into a preallocated buffer; a separate writer thread computes a CRC32C, writes a temporary
file and renames it atomically. The newest three are kept. A snapshot with a bad name, length,
checksum, schema or content is skipped with a WARN naming the reason.

**Replay.** On startup the venue loads the newest valid snapshot (or none), replays the inbound
recording from the command after it to the end, and checks that the applied seq equals the last
journaled seq. Replay uses the same apply path as live matching, on the engine thread.

**The D13 floor.** During replay every event still takes its seq, but an event whose seq is at or
below the last seq in the outbound recording is suppressed. An event above it (produced before a
crash but not yet recorded) is published and recorded once. At the floor, the regenerated event is
compared field by field with the last recorded one. A snapshot newer than the outbound recording is
skipped in favour of an older one or a full replay, so the unrecorded tail is always regenerated.

**Refusals.** A mismatch stops startup with exit code 2 and a message that says what to do:

| Mismatch | Remedy in the message |
|----------|-----------------------|
| Snapshot beyond the journal (the journal lost commands) | move the newer snapshots aside |
| Journal replaced or deleted (recording id differs, position before its start) | restore the archive or delete the snapshots |
| Replay ends short, or a seq mismatch | names the expected and actual seqs |
| Outbound recording ends beyond what replay regenerates, or exists while the inbound journal is empty | restore the archive from a consistent backup or move the data directory aside |
| The regenerated event at the floor differs from the recorded one | run the build that wrote this data |
| A last fragment the Archive still cannot verify after the automatic repair below | the exact `ArchiveTool verify` command, generated at runtime |
| Data written before sessions existed (see [Known limitations](#known-limitations)) | move the data directory aside |
| A configuration value that does not parse, or a reachable database with something wrong in it | names the variable or the reason |

A missing outbound recording with inbound history present is the one case that rebuilds instead of
refusing: a full replay regenerates and records every event once.

**A record cut short by a crash.** Before the Archive opens a recording that a crash left open, the
venue checks the last record's CRC32C (`journal.TailRepair`). If it fails, that one record is cut and a
WARN names the stream, position and length. An outbound event is regenerated by replay. An inbound
command was never applied if only the process died, because the engine reads no further than the
Archive's completed writes; after a machine crash a client may already have seen events for it. A record
whose checksum holds is never cut, so one this build cannot decode still refuses startup.

**Restart soon after a crash.** A crashed media driver's heartbeat stays fresh for up to 10 s, and
a start during that window is refused by Aeron. `Journal.launch` retries once, after 11 s, with a
WARN. A live second instance keeps its heartbeat fresh, so the retry is refused too and the venue
exits 2 without touching the running one.

**Fail-stop.** An exception in the sequencer, the engine agent or the outbound recorder logs
`FATAL ... venue halted` and calls `Runtime.halt(70)`, skipping the shutdown hook on purpose. The
next start recovers from the newest snapshot and the journal. Rejected orders are normal outputs,
not failures.

---

## Durability guarantee

Stated exactly as SRS §3.9 has it: a command counts as journaled once Aeron Archive has written it
to the recording file, which places it in the operating system's page cache. The Archive runs with
`fileSyncLevel 0` and does not force data to disk on each write. A journaled command therefore
survives a crash of the exchange process, but the last moments before a failure of the whole
machine (a power loss, a kernel panic) can be lost. The outbound recording has the same guarantee.

Snapshots are not fsynced either: forcing them would make "snapshot ahead of journal" after a power
loss more likely, and a torn snapshot fails its checksum and is skipped. The engine never processes
an unjournaled command.

---

## Sessions and the calendar

The venue has trading days. `SESSION_OPEN` and `SESSION_CLOSE` are commands on the inbound ring,
sequenced and journaled like orders, and acknowledged by `SESSION_OPENED` and `SESSION_CLOSED`
events that reach clients as SESSION frames. `SESSION_OPEN` carries every value that affects
matching (business date, symbol, tick size, lot size, price scale), so replay never needs the
database.

- **NEW is rejected while closed** (`ORDER_REJECTED`); CANCEL is accepted in either state.
- **Auto-open:** with `SESSION_AUTO_OPEN=true` (the default) the session controller opens today, in
  `SESSION_TIME_ZONE`, at startup if it is a trading day, before the port binds.
- **The calendar roll:** a scheduler thread ticks every second. A session still open on an earlier
  date is closed (with a snapshot at close), then today is opened if it is a trading day. A date with
  no row in `trading_calendar` is a trading day, so the demo trades every day. Sessions span the
  whole calendar day; there are no intraday hours.
- **Graceful shutdown never closes the day.** A restart is not the end of the trading day: GTC orders
  persist through the snapshot and the journal, and the next start resumes the open session. Closing
  on every restart would also run end-of-day clearing on every restart.

```mermaid
stateDiagram-v2
    [*] --> Closed: first start, never opened
    Closed --> Open: SESSION_OPEN for today (auto-open, trading day)
    Open --> Open: restart on the same day (recovered, trading resumes)
    Open --> Closed: SESSION_CLOSE when the date rolls past the open day
    Closed --> Closed: today already closed, or not a trading day, or auto-open off
```

Clearing is not a session state: it runs on its own thread once the Reporter has recorded a close,
while the venue is already trading the next day.

A recovered state dated after today (the clock or time zone moved backwards) refuses startup with
exit 2. Once running, the scheduler logs an ERROR and takes no action in that case.

---

## Startup and graceful shutdown

**Startup order** (`Main`, `JournaledPipeline`, `VenueStartup`):

1. Read configuration. With `DB_URL` set, run the schema step (migrate or validate) and open the
   reference source; something wrong in the database refuses startup here, before the journal.
2. Launch the media driver and Archive; open or extend both recordings; load the newest valid
   snapshot and check it against both journals; open the sequencer; subscribe the engine.
3. Build the gateway, the resend service, the server and the publisher, and register the outbound
   and snapshot consumers.
4. Start the consumers; the engine thread replays the journal tail (publishing only what the outbound
   recording lacks) and publishes the recovered book; then the sequencer starts.
5. Create the server's event loops; the session controller issues any session commands on the
   gateway's thread and waits until the engine has applied them; check the venue is still running.
6. Bind the port. Only now can a client connect, so no order arrives before the session is open.
7. Start the session scheduler; with `DB_URL` set, start clearing and the Reporter.

**Graceful shutdown** runs from the JVM shutdown hook on Ctrl+C or a termination signal (exit code
130 on Ctrl+C):

```mermaid
sequenceDiagram
    participant Hook as Shutdown hook
    participant Sched as SessionScheduler
    participant Srv as WebSocketServer
    participant Clr as Clearing
    participant Rep as Reporter
    participant Pipe as JournaledPipeline
    participant Jrn as Journal
    Hook->>Sched: stop (no more session commands)
    Hook->>Srv: stop (clients closed, then RESEND and /api)
    Hook->>Clr: stop (a run in progress commits or rolls back)
    Hook->>Rep: stop (resumes from its checkpoint next start)
    Hook->>Pipe: shutdown
    Pipe->>Pipe: inbound ring drained, every command journaled
    Pipe->>Pipe: engine applies the last journaled seq, agent closed
    Pipe->>Pipe: outbound and snapshot rings drained
    Pipe->>Pipe: final snapshot written
    Pipe->>Jrn: close (both recordings reach their positions, recordings stopped)
    Hook->>Hook: log Shutdown complete
```

Every wait is bounded at 10 s; a wait that times out is logged and shutdown moves on, so the journal
always closes. After a fatal error the drains are skipped. The next start after a clean shutdown
replays nothing.

---

## PostgreSQL

PostgreSQL is the venue's system of record for everything outside the trading day. It is never on
the critical path, and the engine never reads it. Without `DB_URL` the venue runs exactly the same,
with session reference data from configuration and no Reporter, clearing or `/api`.

### Setup

Created by hand once (for example in pgAdmin): a login role `exchange` (no superuser, no createdb,
no createrole) and the databases it owns, `exchange_dev` for running and `exchange_test` for the test
suite. Nothing else is ever created by hand: Flyway owns the schema.

| Migration | Adds |
|-----------|------|
| V1 reference data | `instrument` (seeded ASML: tick 100, lot 1, scale 10000), `trading_calendar` (no rows: every day trades), `participant` (seeded 1, House terminal, INTERNAL) |
| V2 accounts | `account`, `account_balance` and `account_position` by business date, `house_position` |
| V3 trading record | `orders` keyed by inbound seq, `executions` keyed by outbound seq, `order_audit` keyed by stream and seq |
| V4 clearing | `clearing_run`, `clearing_obligation` |
| V5 market data and Reporter | `candle` (one-minute), `reporter_checkpoint` |
| V6 Reporter resume | checkpoint positions, session and recording identity; candle key includes the business date; open-orders index |
| V7 clearing runs | run status PENDING or COMPLETE with completion fields; obligation quantity checks |
| V8 report indexes | fills by business date and outbound seq |

Prices and amounts are `bigint` units of $0.0001, timestamps `bigint` epoch nanoseconds, business
dates `int` YYYYMMDD.

**When migrations run.** `DB_MIGRATE_ON_START=true` (the default) runs Flyway migrate at startup.
`false` only validates (pending or changed migrations refuse startup), for a deployment where
`db.MigrateCommand` runs first as its own step: it needs `DB_URL` and exits 0, or 1 with the reason.
Flyway clean is hard-coded off in production.

### The Reporter

One thread replays both recordings from its checkpoint and follows them: order details from the
inbound stream, every event from the outbound stream, attributed to orders through `commandSeq`. It
writes `orders`, `executions`, `order_audit`, one-minute `candle` rows and a PENDING `clearing_run`
row for each closed day, in batches of up to 1,000 events or 200 ms, with the checkpoint in the same
transaction. Every insert is keyed so that applying an event twice changes nothing, so a crash at
any point neither loses nor duplicates a row. It reads only the recordings, never a ring, so a slow
or absent database cannot affect matching. On failure it backs off (250 ms doubling to 30 s) and
resumes from the checkpoint.

### Clearing

When the Reporter records a close, clearing (its own thread) waits until the Reporter's checkpoint has
passed the `SESSION_CLOSED` seq, then in one transaction per date:

- nets each participant's fills per symbol into bought, sold, net quantity and a **cash obligation =
  value bought minus value sold, so a positive obligation means the participant pays**;
- rolls positions forward to the next business date, and for external participants their cash
  (next cash = opening cash minus the obligation); the house rolls its position with no cash row;
- writes `clearing_obligation` and the next date's rows, and marks the run COMPLETE.

**Opening-value semantics.** Each `account_balance`, `account_position` and `house_position` row holds
the opening value of its date. The opening value used for a cleared date is the latest row dated on
or before it (zero if none), so the row at `next_business_date` is the closing value of the cleared
day. Pending dates clear in ascending order. A COMPLETE run writes nothing on a re-run. Invariants
(no lost or double-counted fill, every symbol nets to zero, no overflow, no later-dated row) stop
clearing loudly rather than write a wrong result.

### Unreachable versus inconsistent

| Situation (`DB_URL` set) | Behaviour |
|--------------------------|-----------|
| Unreachable at startup | 3 attempts, 2 s apart, 5 s connect timeout; then an ERROR and the venue starts without it. A recovered open day keeps trading. A day that needs opening stays closed (NEW rejected, `/health` CLOSED) and the scheduler retries every 30 s |
| Unreachable while running | matching continues; the Reporter and clearing back off; `/api` answers 503 `DATABASE_UNAVAILABLE`; `/health` stays 200; the Reporter catches up from its checkpoint when the database returns |
| Reachable but wrong at startup (migration or validation fails, authentication fails, missing database, no instrument row, values the engine refuses) | refuse startup, exit 2, with the reason |
| Inconsistent data while running (SQLState class 22 or 23, an attribution or clearing invariant) | that component's state becomes FAILED and its thread stops; the venue keeps trading; nothing is skipped; restart after fixing |

The venue never falls back to configuration when `DB_URL` is set: that would journal a
`SESSION_OPEN` whose values the database may not hold.

### Schema as built

```mermaid
erDiagram
    participant ||--o| account : "has (external only)"
    account ||--o{ account_balance : "cash by date"
    account ||--o{ account_position : "positions by date"
    instrument ||--o{ account_position : symbol
    instrument ||--o{ house_position : symbol
    instrument ||--o{ orders : symbol
    instrument ||--o{ candle : symbol
    instrument ||--o{ clearing_obligation : symbol
    participant ||--o{ orders : places
    participant ||--o{ executions : "aggressor or passive"
    participant ||--o{ clearing_obligation : owes
    orders ||--o{ executions : "order or passive order"
    orders ||--o{ order_audit : trail
    clearing_run ||--o{ clearing_obligation : nets

    instrument {
        varchar symbol PK
        bigint tick_size
        bigint lot_size
        bigint price_scale
    }
    trading_calendar {
        int business_date PK
        boolean is_trading_day
        text description
    }
    participant {
        bigint participant_id PK
        text name
        varchar participant_type "INTERNAL or EXTERNAL"
    }
    account {
        bigint account_id PK
        bigint participant_id FK "unique"
    }
    account_balance {
        bigint account_id PK, FK
        int business_date PK
        bigint cash "opening value"
    }
    account_position {
        bigint account_id PK, FK
        int business_date PK
        varchar symbol PK, FK
        bigint quantity "opening value"
    }
    house_position {
        int business_date PK
        varchar symbol PK, FK
        bigint quantity "opening value"
    }
    orders {
        bigint inbound_seq PK
        bigint order_id "client ClOrdID"
        bigint participant_id FK
        int business_date
        varchar symbol FK
        varchar side
        varchar ord_type
        varchar time_in_force
        bigint limit_price
        bigint quantity
        bigint display_quantity
        bigint received_ts
        varchar status
        bigint cum_quantity
        bigint last_outbound_seq
    }
    executions {
        bigint outbound_seq PK
        varchar event_type
        bigint order_inbound_seq FK
        bigint order_id
        bigint trade_id "unique when set"
        bigint price
        bigint filled_quantity
        bigint remaining_quantity
        bigint aggressor_order_id
        bigint passive_order_id
        bigint passive_order_inbound_seq FK
        varchar aggressor_side
        bigint aggressor_participant_id FK
        bigint passive_participant_id FK
        int business_date
        bigint event_ts
    }
    order_audit {
        varchar stream PK "IN or OUT"
        bigint seq PK
        bigint order_inbound_seq FK
        bigint order_id
        varchar event
        int business_date
        bigint event_ts
        bigint price
        bigint quantity
        bigint remaining_quantity
    }
    clearing_run {
        int business_date PK
        varchar status "PENDING or COMPLETE"
        bigint close_outbound_seq
        bigint started_ts
        bigint completed_ts
        bigint closed_ts
        int next_business_date
        bigint fill_count
        bigint volume
    }
    clearing_obligation {
        int business_date PK, FK
        bigint participant_id PK, FK
        varchar symbol PK, FK
        bigint bought_quantity
        bigint sold_quantity
        bigint net_quantity
        bigint cash_obligation "positive means pays"
    }
    candle {
        varchar symbol PK, FK
        int business_date PK
        bigint bucket_start_ts PK
        bigint open
        bigint high
        bigint low
        bigint close
        bigint volume
        bigint trade_count
        bigint last_outbound_seq
    }
    reporter_checkpoint {
        smallint id PK "always 1"
        bigint last_inbound_seq
        bigint last_outbound_seq
        bigint inbound_position
        bigint outbound_position
        int session_business_date
        varchar session_symbol FK
        bigint inbound_recording_id
        bigint inbound_recording_ts
        bigint outbound_recording_id
        bigint outbound_recording_ts
    }
```

Foreign keys between the trading-record tables are `DEFERRABLE INITIALLY DEFERRED`, so the Reporter
can write a batch read from both recordings in one transaction. `executions.order_inbound_seq` is
NULL for a rejected cancel of an unknown order.

---

## Configuration and running

Every setting is an environment variable read by `config/ExchangeConfig`. Blank means unset; a
malformed value refuses startup (exit 2) naming the variable.

| Variable | Default | Meaning |
|----------|---------|---------|
| `EXCHANGE_PORT` | `8080` | the one port for `/ws`, `/health` and `/api` (1 to 65535) |
| `EXCHANGE_DATA_DIR` | `data` under the working directory | persistent data: Archive recordings in `archive/`, snapshots in `snapshots/`; must survive restarts |
| `AERON_DIR` | `<java.io.tmpdir>/aeron-exchange` | the media driver's working directory; may be lost on restart |
| `SNAPSHOT_INTERVAL` | `10000` | inbound commands between periodic snapshots |
| `SESSION_AUTO_OPEN` | `true` | open today's session at startup and on the calendar roll (`true` or `false`) |
| `SESSION_TIME_ZONE` | `America/New_York` | the zone in which "today" and the calendar roll are computed |
| `SESSION_SYMBOL` | `ASML` | the instrument (1 to 8 of `[A-Z0-9.]`); with `DB_URL` set, the `instrument` row read |
| `SESSION_TICK_SIZE` | `100` | without `DB_URL` only; the engine accepts only 100 |
| `SESSION_LOT_SIZE` | `1` | without `DB_URL` only; the engine accepts only 1 |
| `SESSION_PRICE_SCALE` | `10000` | without `DB_URL` only; the engine accepts only 10000 |
| `DB_URL` | unset | JDBC URL of the database; unset runs without PostgreSQL, the Reporter, clearing and `/api` |
| `DB_USER` | unset | database user |
| `DB_PASSWORD` | unset | database password; never printed (a `password=` URL parameter is masked too) |
| `DB_MIGRATE_ON_START` | `true` | `true` runs Flyway migrate at startup; `false` validates only |
| `JOURNAL_TERM_LENGTH` | `262144` (256 KiB) | IPC term length for new recordings; a power of two, 64 KiB to 1 GiB |
| `JOURNAL_SEGMENT_LENGTH` | `16777216` (16 MiB) | Archive segment file size; a power of two, at least the term length (preallocated) |
| `ENGINE_IDLE_STRATEGY` | `backoff` | how the engine agent waits: `backoff`, `sleeping`, `yielding` or `busy-spin` (benchmarks only) |
| `JOURNAL_ARCHIVE_THREADING` | `shared` | Archive threads: `shared` (one) or `dedicated` (three) |
| `BOOK_DEPTH_LEVELS` | `500` | levels a side in each BOOK frame, 20 to 1,000; production `60` (see below) |

Test-only variables, read by the test suite and never by the venue: `TEST_DB_URL`, `TEST_DB_USER`,
`TEST_DB_PASSWORD`. They must point at `exchange_test`; the suite refuses to clean any database whose
server-reported name is not exactly `exchange_test`. With `TEST_DB_URL` unset the database test
classes are skipped and the skip is reported.

**Book depth.** `BOOK_DEPTH_LEVELS` caps the levels a side the snapshot ring carries and every BOOK
frame sends, best first; a deeper side keeps its best levels and drops the rest. Each slot of the ring is preallocated
at the cap at startup (about 16.5 MB for the 1,024 slots at 500, about 0.8 MB at 20), so publishing a
snapshot still allocates nothing, and the work per snapshot follows the levels actually copied, not the
cap. Production runs `60` (`credo.env`), a little above the bots' 45-level ladder, which bounds the
frame one participant can force by resting a very deep book (about 1.85 KB a frame); the code default
`500` carries full depth for development. The value is read at startup: changing it on the server takes
effect when the exchange restarts, with no new image.

**The JVM flag.** Agrona needs `--add-exports java.base/jdk.internal.misc=ALL-UNNAMED` on every JVM
that runs the venue, on JDK 21 and 25 alike. Without it the first buffer access fails with
`IllegalAccessError`. Surefire, the Maven execution and the IntelliJ run configuration already pass
it.

**Ways to run** (from `app/backend`, with JDK 21 or later):

```bash
mvn -q compile exec:exec@exchange
```

```bash
mvn -q compile exec:exec@migrate
```

The first runs `Main` with the flag on the JDK Maven runs on. The second runs `db.MigrateCommand`
(requires `DB_URL`). In IntelliJ, use the shared run configuration **Exchange Main**
(`.run/Exchange Main.run.xml`: the flag, working directory `app/backend`). For a graceful stop with
Ctrl+C, run `java` directly rather than through Maven so the signal reaches the venue's JVM.

---

## Deployment

The venue runs at **https://davidsexchange.com** on one server, `credo-exchange-01` (a KVM guest with 4 vCPU,
16 GB and a 100 GB disk, Linux 6.8). Operational detail lives in [`deploy/README.md`](deploy/README.md); this
section is the overview.

### The stack

- **Caddy**, native on the host (apt, systemd): TLS, HTTP/3, the `www` redirect, the static terminal from
  `/var/www/directroute/current`, and exact-path reverse proxying of `/ws`, `/health`, `/api`, `/api/*`,
  `/market/*` and `/auth/*` to the venue on `127.0.0.1:8080`. It sets no `trusted_proxies`, so it replaces any
  `X-Forwarded-For` a visitor sends.
- **Docker Compose**, project `credo` in `/opt/credo`, four services from one settings file (`credo.env`, mode
  600; every key is in `deploy/credo.env.example`):
  - `postgres` (`postgres:17`, named volume, nightly dumps);
  - `migrate`, a one-shot `db.MigrateCommand` that must exit 0 before the venue starts (the venue only validates);
  - `exchange`, the image `credo-exchange:<first 12 hex of the commit>`, with its embedded Aeron media driver and
    Archive, the journal and snapshots on `/srv/credo/data`, publishing only `127.0.0.1:8080`;
  - `bots`, the same image running the five strategies, at the fixed address `172.30.0.10` (how they quote, their
    settings and the soak harness: [`app/backend/BotsREADME.md`](app/backend/BotsREADME.md)).
- Exactly one exchange instance ever exists: no replicas, and a deploy stops the old venue (graceful shutdown,
  snapshot) before the new one recovers. The firewall allows 22, 80 and 443 only.

| URL | What answers |
|-----|--------------|
| `https://davidsexchange.com/` | the terminal (`/trading`, `/charts` and every React route fall back to `index.html`) |
| `wss://davidsexchange.com/ws` | the venue's WebSocket |
| `/health`, `/api/...`, `/market/ignition`, `/auth/...` | the venue's HTTP routes, same origin |
| `https://www.davidsexchange.com/` | a permanent redirect to the apex |

### Operating it

Every command runs from Git Bash on the PC (not PowerShell, which corrupts binary data piped to ssh), against
`david@104.204.69.188` with key-only ssh.

```bash
deploy/deploy.sh
```

Deploys HEAD: refuses a dirty tree or an unpushed HEAD, builds the frontend and the image from `git archive
HEAD`, ships the image over ssh, stops the bots then the exchange, runs `migrate`, waits for `/health` 200, then
switches the static release. It prints the previous tag and its rollback line.

```bash
deploy/deploy.sh --tag <previous tag>
```

Rollback (or forward) to a tag still on the server, with no build. A tag below the schema floor (a newer
migration or snapshot version already ran) is refused unless `--force`.

```bash
deploy/deploy.sh --check --password
```

One PASS, FAIL, WAIT or SKIP line per item: services, `/health`, ignition, recovery and session lines, access
counters, network addresses, disk, retention, backups, the static link, and the rows through Caddy (`/health`,
`/market/ignition`, an `/api` report, and the served bundle checked byte for byte and for forbidden strings).
The Caddy rows follow the live access mode: with the password while the site is private, without it once public.

```bash
deploy/deploy.sh --drill
```

Restores the newest nightly dump into a scratch database and compares its counts with the live one.

```bash
deploy/deploy.sh --restart-exchange
```

Restarts the exchange alone under running bots and reports the shutdown snapshot, the recovery and every bot's
catch-up timing.

```bash
deploy/deploy.sh --crash-exchange --yes
```

A hard kill: SIGKILL from the host to the exchange's main process (`docker kill` would count as a manual stop).
The restart policy brings the same container back; the script proves the restart came from the policy, and
reports the replay, the sequence continuing and the bots' catch-up.

```bash
deploy/deploy.sh --bounce-postgres --yes
```

Stops PostgreSQL alone, shows the venue matching and `/api` answering 503 while it is down, starts it again and
waits until the Reporter is RUNNING with lag 0.

```bash
deploy/deploy.sh --probe-ports
```

From the PC: 22, 80 and 443 open; 8080, 5432 and 18080 closed.

```bash
deploy/deploy.sh --flood
```

Floods one WebSocket channel through Caddy until the venue closes it with 1008, while a second client with its
own client key keeps getting answers, and checks that no bot lost its connection.

```bash
deploy/deploy.sh --caddy public
```

Installs the repo Caddyfile in public mode (no password, HSTS); `--caddy private` puts the password back.

```bash
deploy/bench/bench.sh start --stop-venue
```

The server measurement run (P16-12): stops the venue, runs the benchmark matrix in a container, and starts the
venue again; `status` and `fetch` follow it.

### Retention and the disk guard

- **Journal:** the current day plus 2 closed business days (`JOURNAL_RETENTION_DAYS`). Old Archive segments are
  purged, never past the oldest snapshot recovery may use or the Reporter's checkpoint; a Reporter that is not
  RUNNING holds retention back.
- **Database:** orders, executions and audit rows are kept for the newest 14 COMPLETE business dates
  (`DB_RETENTION_DAYS`), deleted in small batches after each clearing run and once a day. Before a date's rows go,
  its exact per-symbol figures are written to `daily_summary`, which is kept forever with candles, clearing
  results, balances and positions. `/api/trades` and `/api/reports/statement` answer `410 {"error":"PURGED"}` for
  a purged date; the daily and volume reports keep answering from `daily_summary`.
- **Disk guard:** a WARN below 15 GiB free; below 5 GiB the venue refuses NEW orders (cancels still pass) until
  6 GiB are free again; the Archive's floor is 1 GiB, at or below which the venue will not start. A disk that
  fills anyway is a fail-stop: the recording fails, the engine halts with every applied command journaled, and
  each restart refuses before writing until space is freed.

### Backups

`pg_dump -Fc` runs nightly at 06:15 UTC (after the New York roll and clearing in winter and summer time) into
`/srv/credo/backups`, and 14 dumps are kept. The restore drill (`--drill`) has been run against the server's own
dumps. A restored dump can resume the Reporter only while the journal still holds its checkpoint, so
`JOURNAL_RETENTION_DAYS` must stay at 1 or more (P16-7 finding 5).

### Public access limits

- **Three token buckets** on every inbound WebSocket frame of a public connection, applied before the frame is
  parsed: its channel (10 a second, burst 30), its client address (10 a second, burst 30), and one venue-wide
  public bucket (20 a second, burst 100). A frame is admitted only if all three have a token, so a dropped frame
  never reaches the gateway, the journal or the book.
- **The 1008 close:** a channel that stays over its own or its client's limit for 5 s is closed with status 1008.
  The public bucket drops but never closes.
- **Connection caps:** 200 public connections venue-wide and 10 per client address, refused at the upgrade with
  503. The client address is Caddy's `X-Forwarded-For`, honoured only from the Compose gateway.
- The bots' address is exempt from every limit. Public RESEND is off in production (the terminal does not use it).

### Limitations of the public site

- **The public bucket is shared.** A few clients each just under their own limit can take the venue-wide bucket
  from everyone else (P16-9 finding 3).
- **A dropped frame is silent.** A NEW that is dropped gets no answer and stays PENDING in the blotter; a dropped
  reprice cancel ends through the terminal's reprice timeout (P16-9 finding 4).
- **HTTP is not rate limited, except `/auth`.** `/health`, `/api` and `/market` pass no bucket; the `/api` executor's BUSY answer
  bounds the database work and `/market/ignition` is cached (P16-9 finding 5).
- **Every visitor is participant 1 and sees every execution.** EXEC is broadcast, so any visitor sees every fill
  and could cancel another visitor's order by guessing its ClOrdID. Per-participant routing in the external
  participants phase closes this (D15).

### Thread layout in production

Production runs layout **C2**: the engine busy-spins (`ENGINE_IDLE_STRATEGY=busy-spin` in `credo.env`), the Archive
and media driver run SHARED with a backoff idle strategy, the rings block, and Netty, the Reporter, clearing and
PostgreSQL wait or block. At the venue's real rate it is measurably better than the code default (C1) at p50 and
p99, shows no measurable difference at p99.9 and is worse at p99.99, and it keeps to one spinning thread on four
vCPUs. The code default stays backoff, for development machines. C3 (journal yielding as well) is the fastest at
p50 and p99 closed but worse at p99.9 and under load, and it adds a second always-hot thread, so it waits for
Synteq to confirm that the four vCPUs are dedicated physical cores (D17).

### Measured on the server

Measured in P16-12 on `credo-exchange-01`: Linux 6.8, Intel Xeon Platinum 8260 KVM guest, 4 vCPU (one thread per
core as exposed), 16 GB, no swap, Docker 29.10, JDK 21.0.12 in a `maven:3.9-eclipse-temurin-21` container with
`--memory 6g`, the Aeron directory on `/dev/shm` and the Archive on the root disk, with the live venue stopped.
Latency cells ran 3 interleaved replicates; a triple is min/median/max of the replicates. The open-loop sender
fell up to 5 to 11 ms behind schedule at times, so open-loop tails are upper bounds. These figures are not
comparable with the desktop figures under [Performance](#performance), and none is combined with them.

| Measurement | Result |
|-------------|--------|
| Matching engine alone | 20,248,411 orders/s, error 328,461 (JMH, 3 forks x 10) |
| Pipeline, unjournaled reference (engine busy-spin) | 629,658 orders/s, error 21,812 |
| Pipeline, journaled, engine busy-spin, rings blocking | 349,041 orders/s, error 18k |
| C1 code defaults (engine backoff, journal backoff, SHARED, rings blocking), closed loop | p50 104/106/106 us, p99 168 us, p99.9 255/279/295 us, p99.99 0.97/1.12/1.15 ms |
| C2 production (engine busy-spin, the rest as C1), closed loop | p50 71 us, p99 114/117/119 us, p99.9 287/393/652 us, p99.99 1.99/2.27/2.74 ms |
| C3 (engine busy-spin, journal yielding), closed loop | p50 24/27/30 us, p99 45/50/51 us, p99.9 683/803/931 us |
| Open loop at 20,000 orders/s | C1 p50 89 us, p99 0.36 to 1.04 ms; C2 p50 44 us, p99 0.94 to 1.23 ms; p99.9 between 2.6 and 4.9 ms for all six layouts measured |
| Full-window RESEND read, warm cache | about 93 MiB/s (100 and 400 MiB recordings, 5 reads each, spread under 2%) |
| `--restart-exchange` on the live venue, 327 MiB outbound window | `/health` 200 after 5 s, recovery 949 ms with 0 replayed; each full read 3.50 to 3.65 s, served one at a time; all 5 bots caught up 18 s after `/health` 200 |
| Database purge, 4 COMPLETE dates (9,313,055 rows) | a full day in 41 to 62 s |

What the data supports, and no more:

- C2 is measurably better than C1 at p50 and p99 (non-overlapping replicates), shows no measurable difference at
  p99.9, and is worse at p99.99 (about 2.3 against 1.1 ms).
- C3 is the fastest at p50 and p99 closed, but worse at p99.9 closed and at p99 under load.
- Journal throughput is not raised by engine spinning (the ranges overlap).
- Spinning rings collapse under load on 4 vCPU; a DEDICATED Archive shows no consistent gain; CPU sets are mixed.
  None is adopted.
- The latency blip of a journal purge is real at p99.9 and above under a purge every second; in production a
  16 MiB segment lasts hours, so purges are a few a day.

**No seek fix yet.** A full-window catch-up read takes about 3.6 s and the reads are served one at a time, so five
bots are back 18 s after an exchange restart under running bots, with the venue matching throughout, and a deploy
never triggers it (it restarts the bots fresh). Starting the read at a snapshot's outbound position is carried
forward.

---

## Wire protocol

One WebSocket at `ws://host:port/ws` (exact path; `/ws/` or a query string gets 404). All prices
are `long` units of $0.0001.

**In:**

```json
{"type":"NEW","clOrdId":1001,"side":"BUY","ordType":"LIMIT","tif":"GTC","price":1480000,"qty":30,"maxFloor":0,"symbol":"ASML"}
{"type":"CANCEL","clOrdId":1008,"origClOrdId":1001}
{"type":"RESEND","fromSeq":17}
{"type":"L3_SUBSCRIBE"}
{"type":"L3_UNSUBSCRIBE"}
```

`ordType` is `LIMIT` or `PEG_MID` (price `-1`), `tif` is `GTC`, `IOC` or `FOK`, `maxFloor` above 0
makes an iceberg; missing values default to `LIMIT`, `GTC` and 0. A malformed or unknown frame is
logged and dropped.

**Out** (examples from a live run):

```json
{"type":"EXEC","seq":7,"execType":"ORDER_PARTIALLY_FILLED","orderId":1006,"tradeId":1,"price":1510000,"filledQuantity":15,"remainingQuantity":5,"aggressorOrderId":1006,"passiveOrderId":1003,"aggressorSide":"BUY","aggressorParticipantId":1,"passiveParticipantId":1,"timestamp":1794253914685663800}
{"type":"BOOK","bestBid":1490000,"bestAsk":1510000,"maxLevels":60,"bids":[[1490000,20],[1480000,30]],"asks":[[1510000,20],[1520000,10]],"lastSeq":8,"timestamp":1794253914685663700}
{"type":"SESSION","seq":19,"state":"OPEN","businessDate":20261110,"timestamp":1794254415957247200}
{"type":"RESEND_COMPLETE","fromSeq":17,"toSeq":20,"count":4}
{"type":"RESEND_REJECTED","fromSeq":17,"reason":"BUSY"}
{"type":"L3_SNAPSHOT","seq":812,"execSeq":16620411,"businessDate":20261211,"timestamp":1797022800123456789,"bids":[[2301500,[[16619877,300],[-2,100]]]],"asks":[[2301600,[[16620001,500]]]]}
{"type":"L3","seq":813,"event":"EXECUTE","ref":16620001,"side":"SELL","price":2301600,"qty":200,"tradeId":694301,"execSeq":16620412,"timestamp":1797022800223456789}
{"type":"L3_DROPPED","reason":"SLOW","seq":813}
{"type":"L3_REJECTED","reason":"INTERVAL","retryAfterMs":1400}
```

- **EXEC** carries the outbound `seq`; execution types are `ORDER_ACCEPTED`, `ORDER_FILLED`,
  `ORDER_PARTIALLY_FILLED`, `ORDER_CANCELLED`, `ORDER_REJECTED`, `ORDER_EXPIRED`. One EXEC per trade,
  naming the aggressor; the passive order gets no EXEC of its own. `ORDER_ACCEPTED` also carries
  `"ref"`, the order's public reference (the inbound seq of its NEW), so a terminal can find its own
  orders in L3; RESEND carries the same bytes.
- **BOOK** is sent on connect (the cached latest book) and after every command; `lastSeq` is the last
  EXEC seq it reflects. Every BOOK frame is a **full snapshot** of the book to the venue's depth cap,
  never an update: a client replaces its book wholesale. `maxLevels` is that cap (`BOOK_DEPTH_LEVELS`),
  so a side with fewer levels is the whole side, and a side with exactly `maxLevels` may have been cut.
  A client that meets a frame without `maxLevels` (a venue before P22-6) reads it as 20. BOOK frames are
  not journaled and not replayed by RESEND.
- **FIX** (`{"type":"FIX","direction":"INBOUND","raw":...,"seqNum":N,"timestamp":T}`) echoes, to the
  sending channel only, the exact FIX bytes the parser consumed, SOH delimiters included.
- **SESSION** carries `SESSION_OPENED` and `SESSION_CLOSED` with their seq; EXEC and SESSION share one
  seq space.
- **RESEND** replays every recorded event from `fromSeq` to the requesting channel only, byte-identical
  to the live frames, then `RESEND_COMPLETE` (`toSeq` is the last seq sent; with `count` 0 it is the
  recording's last seq). A `fromSeq` below 1 resends from 1; one beyond the end sends `count` 0.
  `RESEND_REJECTED` reasons: `IN_PROGRESS` (this channel already has one pending), `BUSY` (more than 4
  queued venue-wide), `FAILED` (a stall or read error; retry from the last seq received).
- **L3** (market by order) is opt-in: `L3_SUBSCRIBE` is answered with `L3_SNAPSHOT` (every displayed
  resting order, levels best first, orders in queue order as `[ref, qty]`, correct as of L3 `seq`), then
  every `L3` event from `seq` + 1. Events are `ADD` (joins the back of its level), `EXECUTE` (`qty`
  executed, `tradeId`; at 0 displayed the order leaves its level, so a full fill has no DELETE),
  `DELETE` (left by cancel) and `RESET` (never sent: it happens before the port binds). An iceberg
  refresh is EXECUTE to 0, then ADD with the same `ref` at the back. Pegs never appear. Every event
  carries every key; `tradeId` is -1 except on EXECUTE. The L3 `seq` is gap-free, starts at 1 when
  the venue starts and does not reset at the date roll; `execSeq` is the EXEC seq reporting the same
  change. No owner, ClOrdID or participant appears in any L3 frame. `L3_UNSUBSCRIBE` stops the stream.
  `L3_DROPPED` ends a subscription: `SLOW` (unwritable continuously for 2 s), `UNAVAILABLE` (the
  builder stopped serving L3), `RESET`. `L3_REJECTED` refuses a subscribe: `INTERVAL` (a public client
  may subscribe once every 2 s per address; exempt addresses skip it) or `UNAVAILABLE`, each with
  `retryAfterMs`. L3 frames pass the public access limits like any other frame.
- **L3 client rule:** apply events in L3 seq order; buffer while the snapshot is awaited, discard
  events at or below its `seq`; a gap or a seq going backwards means resubscribe, and so does a
  reconnect. A BOOK with `lastSeq` S equals the L3 book after every event with `execSeq` up to S, but
  BOOK and L3 reach a channel by separate paths: a BOOK can arrive before its own command's L3 events,
  so never assume an order between the two streams.

**Client rule: dedupe by seq.** Live and resent frames reach a channel from different threads with no
ordering between them, so a client can see a seq twice, in either order. Frames with the same seq are
identical: keep one per seq and apply in seq order. After `RESEND_COMPLETE` with `toSeq` M, every seq
up to M has been delivered.

---

## /health

`GET /health` on the same port, `Cache-Control: no-store`. From a live run with a database:

```json
{"running":true,"session":"OPEN","businessDate":20261110,
 "appliedInboundSeq":18,"journaledInboundSeq":18,"recordedOutboundSeq":19,"publishedOutboundSeq":19,
 "reporter":{"state":"RUNNING","inboundSeq":18,"outboundSeq":19,"outboundLag":0},
 "clearing":{"state":"IDLE","lastClearedDate":20261109,"pendingDate":null,"heldBy":null},
 "journal":{"inbound":{...},"outbound":{...},"retention":{...}},
 "database":{"retention":{...}},
 "disk":{...},"access":{...},
 "l3":{"state":"UP","seq":417,"subscribers":0}}
```

| Field | Meaning |
|-------|---------|
| `running` | recovery finished and no fatal error |
| `session`, `businessDate` | `OPEN` with the open day, or `CLOSED` with the last closed day (null if none) |
| `appliedInboundSeq` | last command the engine applied |
| `journaledInboundSeq` | last command the sequencer offered to the recorded stream (can trail applied by one for an instant) |
| `recordedOutboundSeq`, `publishedOutboundSeq` | last event offered to the outbound recording, and last published on the outbound ring |
| `reporter` | `state` (STARTING, RUNNING, BACKING_OFF, FAILED, STOPPED), its checkpoint seqs, and `outboundLag` behind the recording; absent without `DB_URL` |
| `clearing` | `state` (STARTING, IDLE, WAITING, HELD, BACKING_OFF, FAILED, STOPPED), `lastClearedDate`, `pendingDate`, and `heldBy` (the Reporter, when it is not RUNNING); absent without `DB_URL` |
| `journal` | always: `inbound` and `outbound` (recordingId, startPosition, recordedPosition, bytesOnDisk) and `retention` (enabled, days, closesSeen, lastRunTs, outcome, skipReason, lastPurgeTs, lastPurge, asOfTs) |
| `database` | with `DB_URL`: `retention` (enabled, days, lastRunTs, outcome, skipReason, purgedThrough, lastPurgeTs, rowsDeleted, asOfTs) |
| `disk` | always: freeBytes, totalBytes, dataBytes, warnBelowBytes, stopBelowBytes, `state` (OK, LOW, STOP), newOrdersRefused, retentionHeld, asOfTs |
| `access` | always: connections (public, exempt, clients, idleClients), framesDropped (channel, client, public), closed1008, upgradesRefused (venue, client), xffFallback, resendsRefused; in memory, so a restart zeroes them |
| `l3` | the L3 builder: `state` (UP, or UNAVAILABLE once its book diverged from the engine's), `seq` (last L3 seq, 0 before the first event), `subscribers`; informational |

**200 versus 503.** 200 while `running` is true, 503 with the same body otherwise. In production a
fatal error halts the JVM at once, so 503 is seen only in the instant before the halt. The Reporter
and clearing never change the status: a database outage leaves `/health` at 200, and neither do
`journal`, `database`, `disk`, `access` or `l3`. Other methods get
405 with `Allow: GET`.

---

## /api

Read-only HTTP GET reports from the database, served only when `DB_URL` is set: without it every
`/api` path answers 404. Queries run on a dedicated executor (2 threads, at most 16 requests queued
or running), on read-only REPEATABLE READ connections with a 5 s statement timeout, never on a Netty
event loop. Parameters are checked on the event loop first, so a bad request never takes an executor
slot.

| Route | Parameters |
|-------|------------|
| `/api/trades` | `date`, optional `afterSeq`, `limit` |
| `/api/reports/daily` | `date` |
| `/api/reports/volume` | `from`, `to`, optional `symbol` |
| `/api/reports/statement` | `participantId`, `date`, optional `afterSeq`, `limit` |
| `/api/candles` | `symbol`, `date`, optional `interval` |

Dates are YYYYMMDD (19700101 to 99991231); `limit` defaults to 100, at most 1,000; a volume range is
at most 366 days, both ends included; `interval` is 1 (default), 5, 15, 30 or 60 minutes. Trades and
statements page by keyset on `outbound_seq`: pass `nextAfterSeq` back as `afterSeq`.

**Every response** carries:

- `asOfOutboundSeq`: the Reporter's checkpoint, read in the same snapshot as the rows, so the rows are
  exactly those up to that seq;
- `dayStatus`: `OPEN` (the session is open on that date), `CLOSED` (closed, clearing PENDING),
  `CLEARED` (clearing COMPLETE) or `NONE` (no session recorded for that date). It reflects what the
  Reporter has written, so a day the engine has just opened reads `NONE` until the Reporter catches up.

Obligations and closing values are null unless the day is `CLEARED`.

**VWAP rule.** Notional (price times quantity) is summed exactly in SQL; VWAP is notional divided by
volume, rounded half even in integer arithmetic, and the exact `notional` and `volume` are returned
beside it so a client can recompute it.

Examples from the acceptance run (20261109 cleared, 20261110 open):

`GET /api/reports/daily?date=20261109`

```json
{"businessDate":20261109,"dayStatus":"CLEARED","asOfOutboundSeq":19,
 "clearing":{"status":"COMPLETE","closeOutboundSeq":18,"closedTs":1794254415843209400,"completedTs":1794254417057476800,
             "nextBusinessDate":20261110,"fillCount":7,"volume":52},
 "symbols":[{"symbol":"ASML","tradeCount":7,"volume":52,"notional":78370000,"vwap":1507115,
             "open":1510000,"high":1510000,"low":1490000,"close":1510000,
             "firstTradeTs":1794253914685663800,"lastTradeTs":1794254321499450100}],
 "obligations":[{"participantId":1,"symbol":"ASML","bought":52,"sold":52,"net":0,"cashObligation":0}]}
```

`GET /api/trades?date=20261110`

```json
{"businessDate":20261110,"dayStatus":"OPEN","asOfOutboundSeq":20,
 "trades":[{"outboundSeq":20,"tradeId":8,"timestamp":1794254450766907900,"symbol":"ASML","price":1500000,"quantity":6,
            "aggressorSide":"SELL","aggressorOrderId":1016,"passiveOrderId":1013,
            "aggressorParticipantId":1,"passiveParticipantId":1}],
 "nextAfterSeq":null}
```

`GET /api/reports/volume?from=20261109&to=20261109`

```json
{"from":20261109,"to":20261109,"symbol":null,"asOfOutboundSeq":19,
 "days":[{"businessDate":20261109,"dayStatus":"CLEARED","symbol":"ASML","tradeCount":7,"volume":52,"notional":78370000,"vwap":1507115}],
 "totals":[{"symbol":"ASML","tradeCount":7,"volume":52,"notional":78370000,"vwap":1507115}]}
```

`GET /api/reports/statement?participantId=1&date=20261109&limit=2` (one row per leg, from the
participant's side; a self-trade shows both legs and `limit` counts trades)

```json
{"participant":{"participantId":1,"name":"House terminal","type":"INTERNAL","accountId":null},
 "businessDate":20261109,"dayStatus":"CLEARED","asOfOutboundSeq":19,
 "fills":[{"outboundSeq":7,"tradeId":1,"timestamp":1794253914685663800,"symbol":"ASML","role":"AGGRESSOR","side":"BUY","price":1510000,"quantity":15},
          {"outboundSeq":7,"tradeId":1,"timestamp":1794253914685663800,"symbol":"ASML","role":"PASSIVE","side":"SELL","price":1510000,"quantity":15},
          {"outboundSeq":8,"tradeId":2,"timestamp":1794253914685663800,"symbol":"ASML","role":"AGGRESSOR","side":"BUY","price":1510000,"quantity":5},
          {"outboundSeq":8,"tradeId":2,"timestamp":1794253914685663800,"symbol":"ASML","role":"PASSIVE","side":"SELL","price":1510000,"quantity":5}],
 "nextAfterSeq":8,
 "obligations":[{"symbol":"ASML","bought":52,"sold":52,"net":0,"cashObligation":0}],
 "cash":null,"positions":[{"symbol":"ASML","opening":0,"closing":0}]}
```

The house (internal) participant shows positions only; an external participant also shows cash.

`GET /api/candles?symbol=ASML&date=20261109&interval=5` (aggregated from the one-minute rows:
epoch-aligned, half-open buckets, never mixing two business dates)

```json
{"symbol":"ASML","businessDate":20261109,"dayStatus":"CLEARED","intervalMinutes":5,"asOfOutboundSeq":19,
 "candles":[{"bucketStartTs":1794253800000000000,"open":1510000,"high":1510000,"low":1510000,"close":1510000,"volume":20,"tradeCount":2},
            {"bucketStartTs":1794254100000000000,"open":1490000,"high":1510000,"low":1490000,"close":1510000,"volume":32,"tradeCount":5}]}
```

**Errors.** Error bodies are fixed and never echo the request.

| Status | When |
|--------|------|
| 400 `BAD_REQUEST` | an unknown, repeated, missing or out-of-range parameter |
| 404 `NOT_FOUND` | an unknown path (a trailing slash included), an unknown participant or symbol, or any `/api` path when `DB_URL` is unset |
| 405 `METHOD_NOT_ALLOWED` | a method other than GET, with `Allow: GET` |
| 503 `BUSY` | the executor already holds 16 requests; `Retry-After: 1` |
| 503 `DATABASE_UNAVAILABLE` | the database cannot be reached or a statement timed out; `Retry-After: 5`. The venue itself is unaffected |
| 500 | an arithmetic overflow, or anything unexpected |

---

## /auth

Authentication (Phase 24, P24-2), served only with a database; without one every `/auth` path is a 404. While
`AUTH_ENFORCED` is false (the default) every WebSocket channel trades as participant 1, whatever it presents. With it
true, [the upgrade](#who-a-websocket-channel-acts-for) decides.

| Route | Does |
|-------|------|
| `GET /auth/session` | 200 `{kind, participant {id, name, kind, demo}, trader {id, displayName, role}}`, or 401 |
| `POST /auth/login` `{email, password}` | 200 and the session cookie, or 401 `INVALID_CREDENTIALS` |
| `POST /auth/logout` | 204, the session deleted and the cookie cleared |
| `POST /auth/demo` | 200 and a session of the shared CREDO Demo participant, no password |
| `POST /auth/setup` `{token, password}` | a trader link sets the password; an admin link sets the password and answers the TOTP seed once |
| `GET /auth/admin/session` | 200 `{admin {id, displayName, email}}`, or 401 |
| `POST /auth/admin/login` `{email, password, code}` | 200 and the admin cookie, or 401 `INVALID_CREDENTIALS` |
| `POST /auth/admin/totp` `{token, code}` | completes admin enrolment and consumes the link |
| `POST /auth/admin/logout` | 204 |

- **Cookies.** `__Host-credo_session` and `__Host-credo_admin`: `Path=/; Secure; HttpOnly; SameSite=Strict`, with
  `Max-Age` the absolute lifetime. The value is 32 random bytes; the database holds only its SHA-256. Every sign-in
  mints a new token and deletes the session the request's cookie named (no fixation).
- **CSRF.** A POST needs an `Origin` listed in `AUTH_ALLOWED_ORIGINS` (a missing one is refused) and
  `Content-Type: application/json`; otherwise 403. Bodies above 4 KiB are 413, other methods 405 with `Allow`.
  Every answer is `Cache-Control: no-store`.
- **Passwords.** Argon2id (Bouncy Castle, m=19456 KiB, t=2, p=1), stored as PHC strings, 12 to 128 characters.
  An unknown email, a wrong password and a locked login give one answer after the same cost. After
  `AUTH_LOCKOUT_FAILURES` failures a login locks for `AUTH_LOCKOUT_MS`.
- **Admins** sign in with email, password and a TOTP code (RFC 6238, SHA-1, 6 digits, 30 s, one step either
  side) in one step; a code's step is accepted once. Enrolment is one setup link in two steps: `/auth/setup` then
  `/auth/admin/totp`, both inside the link's lifetime. The first admin comes from the `admin-bootstrap` one-shot
  (`deploy/compose.yaml`), which writes its link to a 0600 file and prints only the path.
- **Limits.** Every `/auth` request passes a venue-wide bucket (`AUTH_PUBLIC_RATE` a second); sign-in, setup and
  enrolment a per-address bucket (`AUTH_LOGIN_RATE` a minute); sign-ins a per-email bucket (`AUTH_EMAIL_RATE` a
  minute); `/auth/demo` a per-address bucket (`AUTH_DEMO_RATE_PER_HOUR`). Refusals are 429 with `Retry-After`. The
  work runs on its own executor (2 threads, 16 pending, 503 `BUSY` beyond) with two read-write connections.
- **/health** gains `auth`: `enforced` and counts of sign-ins, admin sign-ins, lockouts, rate-limited requests,
  demo sessions and busy refusals, and of the WebSocket upgrade: `upgrades` (house, session, key, public, refused,
  unavailable), `foreignOrigins`, `authenticatedChannels` and `channelsClosed`. No email, token or address.

### Who a WebSocket channel acts for

A channel is bound to a participant and a trader at its upgrade (P24-3); nothing a client sends can change them. The
gateway stamps both on every command, the journal records them (journal schema 2), and every outbound event is
recorded with its order's owner, which is not on the wire. With `AUTH_ENFORCED=true`:

| The upgrade presents | Result |
|----------------------|--------|
| nothing | signed out: market data only |
| a session cookie and an allowed `Origin` | the session's participant and trader |
| an expired or unknown cookie and an allowed `Origin` | signed out |
| a session cookie and no `Origin` | 403 |
| `Authorization: Bearer <API key>`, with no `Origin` or an allowed one | the key's participant and trader, whatever the cookie |
| an invalid or revoked key | 401 |
| an `Origin` that is not allowed, with or without a credential | 403 |

A full lane or an unreachable database answers 503 with `Retry-After`. A signed-out channel, a VIEWER and a key
without the trade scope get a seq-less `ORDER_REJECTED` for NEW and CANCEL; a signed-out channel's RESEND is answered
`RESEND_REJECTED UNAUTHENTICATED`. Open channels are checked every 30 s, and at once after a sign-out: one whose
session or key has ended is closed with code 4401. An open channel keeps its session from idling, but not past its
absolute lifetime. EXEC frames still go to every channel, so `AUTH_ENFORCED` must stay false until owner routing
(P24-4). Enforcing without `DB_URL` refuses startup.

## The participant terminal

The frontend is a routed two-page terminal styled as an institutional trading screen. The socket
lives above the router, so navigation never drops the connection.

| Route | Contents |
|---|---|
| `/trading` | Book Reader (L1, L2, or L3 market by order with your own orders outlined), cumulative depth curve, trade tape, order entry ticket, open orders blotter, cancel-by-ID ticket, FIX stream inspector |
| `/charts` | Price chart (candles, line, or footprint) with volume, VWAP, your fills and working orders, bid/ask lines, and the order-flow tools: volume profile, cumulative volume delta and footprint, plus SMA, EMA and Bollinger bands with editable parameters; session high, low, VWAP, trade count, last print and a second order ticket |

The order ticket carries side, time in force, order type (limit or midpoint peg), price on the
one-cent tick, quantity and an optional iceberg display quantity. The depth views are fed only by
BOOK frames, apart from the Book Reader at L3, which subscribes to the L3 channel while it is shown; on connect the venue sends the current book, so a terminal that connects after a
restart shows the recovered book at once. The FIX inspector shows the real bytes the parser
consumed. An optional reference market-open line comes from the venue's `GET /market/ignition`, which
fetches the open from the Alpaca market data API with credentials held only by the backend
(`ALPACA_KEY_ID` and `ALPACA_SECRET_KEY` in the venue's environment; without them the route is a
404 and the Open field shows the dash). The terminal does not use RESEND or SESSION frames (see
[Known limitations](#known-limitations)), so its bars, volume profile and CVD cover the
browser session since the tab loaded. Order flow reads each fill's `aggressorSide` from the
wire, never inferring side from price.

The terminal talks only to same-origin paths (`/ws`, `/api`, `/health`, `/market`). Under
`npm run dev` the Vite dev server proxies them to the venue at `EXCHANGE_BACKEND_URL` (default
`http://localhost:8080`); point it at a venue on another port with, for example,
`EXCHANGE_BACKEND_URL=http://localhost:18080` in the shell or in `app/frontend/.env.local`.
`VITE_WS_URL` remains an optional override of the WebSocket endpoint only. Frontend details
(wire contract, pure-helper conventions, test layout) are in [`app/frontend/FrontendREADME.md`](app/frontend/FrontendREADME.md).

---

## Performance

Measured with JMH 1.37 on JDK 21.0.8 on one Windows desktop, background load 5 to 25% of the CPU.
Results hold for that machine; each figure is stated with its conditions, and only figures that the
data supports are quoted.

| Measurement | Result | Conditions |
|-------------|--------|------------|
| Engine throughput | 42.7M ops/s (42,661,877 ± 629,889, 99.9% CI) | engine in isolation, synthetic rest and cross workload, 5 forks, JDK 21 |
| Against the Phase 14 engine | 5.2x faster (Phase 14: 8,157,753 ± 175,225) | same machine, same session, same workload; the cause is the Phase 15 determinism changes, not isolated further |
| Journal sustained rate | about 440k commands/s | the journal alone: the production recorder offering to a recorded Aeron IPC stream on the in-process Archive, one thread, sustained, Archive back-pressure included |
| Unjournaled end to end | 13 µs p50 | gateway receipt to EXEC, in process, closed loop, one order in flight, untuned blocking waits |

**Allocation:** zero-allocation transport; the engine allocates per order (224 B per NEW).

The transport here is the rings, the sequencer, the journal and the SBE codecs, each measured at zero
within error. The engine's 224 B per NEW is the `Order`, boxed map keys and a new `ArrayDeque` per new
price level; an unknown cancel allocates 24 B (a boxed id).

**Journaled latency:** Windows, Archive backoff, about 1 to 2 ms p50; Archive busy-spin, about 37 µs
p50. Linux figures from the production server are under
[Deployment: Measured on the server](#measured-on-the-server), measured separately and never
combined with these.

Why the default journaled figure is high, and why it is a platform finding rather than a journal
cost, is under [Known limitations](#known-limitations).

---

## Design principles

1. **Journal before match.** No command is matched before it is recorded. Everything the venue did
   can be reconstructed from the recordings.
2. **Determinism.** The engine's output depends only on its starting snapshot and the journaled
   commands. Replaying the same journal produces the same book and the same events.
3. **Single writer.** Each ring and each stream has one producer: the gateway on the inbound ring, the
   sequencer on the inbound stream, the engine on both outbound rings, the recorder on the outbound
   stream.
4. **Zero allocation in the transport.** Ring slots are preallocated, carriers are mutable and reused,
   SBE codecs are flyweights over reused buffers. The engine's book structures allocate per order
   (measured above).
5. **Database off the critical path.** PostgreSQL is written from the recordings and read only at
   session boundaries and by `/api`. A slow or absent database delays reporting and clearing, never
   matching.
6. **Logging off the hot path.** Logging happens at the boundaries and on lifecycle events, never in
   the matching loop.
7. **Protocol boundary separation.** FIX parsing and JSON serialization happen only at the edges.
   `FixParser` takes a raw `byte[]` and imports no Netty, Disruptor, Aeron or Agrona type.
8. **Integer money, integer time.** Prices are `long` units of $0.0001 and limit prices must be on the
   tick; nothing rounds a price. Timestamps are `long` epoch nanoseconds.
9. **Fail loudly, never skip.** A journal or data inconsistency stops the component with a message
   that says what to do; nothing is silently dropped or reordered.

---

## Technology stack

| Layer | Technology |
|---|---|
| Language | Java 21 LTS bytecode (`maven.compiler.release=21`); tested on JDK 21 and JDK 25 |
| Build | Maven |
| Rings | LMAX Disruptor 4.0.0 |
| Journal | Aeron 1.53.3 (client, media driver, Archive), Agrona 2.6.1 |
| Encoding | SBE 1.40.2 (code generated at build time) |
| Networking | Netty 4.2.16 (WebSocket and HTTP on one port) |
| JSON | Jackson 2.18.2 (at the boundary only) |
| Database | PostgreSQL 17, pgjdbc 42.7.14, Flyway 13.10.3 |
| Protocol | FIX 4.2 subset (`NewOrderSingle`, `OrderCancelRequest`), hand-rolled parser |
| Logging | SLF4J 2.0 |
| Testing | JUnit 5, JMH 1.37 |
| Frontend | React 19, TypeScript, Vite 8, React Router 7; Vitest 4 and Testing Library |

Deliberately not used: Spring Boot, JPA or Hibernate, Spring Data, Kafka, Chronicle Queue,
QuickFIX/J, `BigDecimal`, `LocalDateTime`, `Optional`, any `BlockingQueue`.

---

## Project structure

```
app/
├── backend/                         Maven module
│   ├── pom.xml
│   └── src/
│       ├── main/java/
│       │   ├── Main.java            assembles the venue; startup and shutdown order
│       │   ├── model/               Order, Side, OrdType, TimeInForce, Status, Prices
│       │   ├── engine/              MatchingEngine, MatchingEngineHandler, DisplayedBookListener, EngineAgent, CommandApplier, CommandGate, SessionRules
│       │   ├── gateway/             OrderGateway, FixParser, FixFrameDecoder, FixConstants
│       │   ├── event/               OrderEvent, ExecutionEvent, BookSnapshotEvent, L3Event, the four Disruptor pipelines (L3Pipeline among them), exception policies
│       │   ├── codec/               SBE adapters for commands and events (generated codecs under target/)
│       │   ├── journal/             Journal (driver and Archive), Sequencer, OutboundRecorder, JournaledPipeline, readers
│       │   ├── recovery/            snapshot codec, store, writer and scheduler
│       │   ├── session/             SessionController, SessionScheduler, VenueStartup, reference sources
│       │   ├── config/              ExchangeConfig
│       │   ├── db/                  Database, Migrator, MigrateCommand, DatabaseReferenceSource
│       │   ├── reporter/            Reporter, EventAttributor, ReporterStore, Candles
│       │   ├── clearing/            Clearing, ClearingStore, Netting, BusinessCalendar
│       │   ├── http/                /api: ApiService, ApiExecutor, ApiParams, ReportStore, Vwap
│       │   ├── net/                 WebSocketServer, HttpRouter (/ws, /health, /api), frame handler, ResendService, L3Requests
│       │   ├── publisher/           WebSocketPublisher, ExecutionFrames, TradeLogger, L3Publisher, L3Frames
│       │   ├── market/              MarketDataService, L3Book
│       │   ├── participant/         the five bots, ordinary participants over WebSocket (see app/backend/BotsREADME.md)
│       │   └── util/                EpochNanoClock, FailStop, VenueStatus, BookFrameCache, L3Status, status views
│       ├── main/resources/
│       │   ├── sbe/                 exchange-schema.xml (journal), snapshot-schema.xml
│       │   └── db/migration/        V1 to V9
│       └── test/java/               unit, integration, database and benchmark sources
└── frontend/                        Vite and React participant terminal (independent build)
```

---

## Building, testing and benchmarking

**Prerequisites:** JDK 21 or later, Maven, Node.js 20.19 or later, and PostgreSQL only if you want the
database features or the database tests.

```bash
cd app/backend
mvn test
```

867 backend tests. With `TEST_DB_URL`, `TEST_DB_USER` and `TEST_DB_PASSWORD` set and PostgreSQL
running, all 867 run; with them unset, 123 database tests are skipped and reported as such.

```bash
cd app/frontend
npx vitest run
```

402 frontend tests in 32 files; type check with `npx tsc --noEmit`. Pure logic tests and component
tests live in separate files, and render tests use an explicit `afterEach(cleanup)`.

Run the terminal with `npm install` then `npm run dev` in `app/frontend`; it connects to the
same-origin `/ws`, which the dev server proxies to `http://localhost:8080` unless
`EXCHANGE_BACKEND_URL` says otherwise. `npm run build` ends with a check that fails the build if
`dist/` contains `localhost:8080`, `ALPACA_` or `APCA-`.

**Benchmarks** live in `app/backend/src/test/java/benchmark/` and never run under `mvn test`. Run them
on JDK 21 from `app/backend`, for example:

```bash
mvn jmh:benchmark -Djmh.benchmarks=MatchingEngineThroughputBenchmark
```

| Benchmark | Question |
|-----------|----------|
| `MatchingEngineThroughputBenchmark` | orders per second through the engine alone |
| `MatchingEngineDepthBenchmark` | insert cost as a function of book depth |
| `MatchingEngineFillWalkBenchmark` | cost of an order walking N price levels |
| `MatchingEngineSnapshotBenchmark` | whether the depth-snapshot read path allocates |
| `OrderAllocationBaselineBenchmark` | the `Order` allocation floor |
| `EngineRejectPathBenchmark` | allocation on the reject and unknown-cancel path |
| `CodecBenchmark` | SBE encode and decode cost, including `commandSeq` |
| `JournalCommandBenchmark` | sequencing and journaling one command |
| `JournalComponentBenchmark` | the journal's sustained rate and allocation |
| `PipelineThroughputBenchmark` | commands per second through the full pipeline, journaled and not |
| `EndToEndLatencyBenchmark` | unjournaled gateway-to-EXEC percentiles (gated JUnit harness, `-De2e.latency=true`) |
| `JournaledEndToEndLatencyBenchmark` | journaled gateway-to-EXEC percentiles, closed or open loop (`-De2e.latency=true`) |

`BenchSupport` holds shared setup. The JMH forks that touch the journal pass the Agrona flag
themselves. Each phase also closes with a manual acceptance run against a live stack.

---

## Known limitations

Stated plainly, because each is a thing a reviewer would find anyway.

- **Journaled latency on Windows is set by the Archive's idle parking.** With the journal in the path
  at the default configuration, p50 end-to-end latency rose 76x over the unjournaled pipeline. The
  cause was isolated by a one-variable experiment: switching only the Archive's idle strategy from
  backoff to busy-spin cut p50 27x, to within 2.8x of unjournaled. The Archive's backoff parks when
  idle, and on this Windows machine a "1 µs" park lasts about 8 ms (median), so a quiet venue, the
  normal case here, pays it on every command. This is a platform and configuration issue, not a cost
  of journaling. Busy-spinning costs a full core per thread, so Phase 16 added the Archive, driver and
  ring wait settings and measured them on the Linux server; the production choice and its figures are
  under [Deployment](#thread-layout-in-production). The Windows figures in
  [Performance](#performance) stand as measured there.
- **`BlockingWaitStrategy` caps the pipeline.** The inbound, outbound and snapshot rings use it (the
  L3 ring's producer side is `BusySpinWaitStrategy`, a no-op signal, and its one consumer polls), so the full pipeline runs far
  below the engine's own rate. The wait strategy is a latency-against-CPU choice made per platform.
- **EXEC is broadcast.** Execution reports go to every connected client, not only the order's owner,
  and accepted and fill events carry an order's remaining quantity, so any client can read an
  iceberg's hidden reserve or a resting peg's size. A duplicate-id reject can mislabel another
  client's row the same way. RESEND replays the same broadcast stream. Closing this needs
  per-participant sessions and routing.
- **L3 references can be linked to ClOrdIDs.** L3 frames carry no owner, but `ORDER_ACCEPTED`
  carries the order's public reference so a terminal can outline its own orders, and EXEC is
  broadcast, so any client can tie an L3 entry to its ClOrdID. It is not a new exposure (the same
  frames already show every order's ClOrdID, price and size) and it closes with per-participant
  routing.
- **Every order is participant 1.** The new-order command carries no participant id, so every fill is
  a house self-trade and the house nets to zero each day. External accounts exist in the schema and
  the clearing path is tested with seeded accounts, but no external participant trades yet.
- **The terminal does not adopt RESEND or SESSION.** It relies on the book sent on connect, drops each
  SESSION frame with a console warning, and learns nothing about the session state on connect. RESEND
  is for programmatic participants. Its session statistics are anchored to the moment it connected.
- **`/health` is unreachable during recovery.** The port binds only after replay and the session
  open, so a health check during a long replay sees a closed port. Periodic snapshots keep replays
  short.
- **Lot size 1 and a fixed tick.** The engine accepts only tick 100, scale 10000 and lot 1 at session
  open and refuses anything else; honouring other values is a matching and protocol change.
- **A COMPLETE clearing run is never recomputed.** Editing `trading_calendar` after a run makes the
  next run stop loudly rather than overwrite a later day.
- **Four PostgreSQL connections** are held for the venue's lifetime: the Reporter, clearing and two
  `/api` workers. Hosted databases with small connection limits need to allow for them.
- **Data written before the session lifecycle is refused.** A journal from before sessions existed
  (commit `ff64995` or earlier) stops startup with exit 2: move that data directory aside; only that
  older build can recover it.
- **Single instrument, no intraday hours, no fees, no auctions or halts.**
- **Trade log lines repeat on recovery**: the regenerated tail is republished to the trade logger.
- **A fractional JSON `qty`** such as 1.5 is truncated to 1 before the FIX parser sees it.
- **Test hygiene:** one recovery test deliberately abandons an engine thread blocked on a full ring,
  and that thread spins a core for the rest of the Surefire run.

---

## Roadmap

Phase 16, containerization and deployment, is built: one container image, a Compose stack with
PostgreSQL, a migration job and the bots on its own server, Caddy and the static terminal, journal
and database retention, a disk guard, public access limits, nightly backups, a deploy and rollback
flow, and the thread layout chosen by measurement on the server (see [Deployment](#deployment)).
Carried from it: per-participant routing (the broadcast limitation), HTTP rate limits, off-box
backups, a faster bots' catch-up read, and C3 once dedicated cores are confirmed. Phases 17 to 23
followed: candles, trading overlays and execution quality, order flow, the liquidity heatmap, the
Book Reader scroll and platform settings, book depth and bot market stability, and market by order (L3).

Later: per-participant sessions and execution routing, a participant id on the order command,
pre-trade risk and a wallet, day and GTD time in force, and terminal adoption of RESEND and SESSION.
