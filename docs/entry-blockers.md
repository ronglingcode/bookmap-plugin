# Entry blocking rules and META investigation

Audited December 8, 2026 against the local Java source. Times below use Pacific
unless marked ET. These are implemented plugin rules, not suggested trading rules.
**Current release: v1.60.** The four-stock watchlist limit has been removed from
configuration loading and entry validation, including extended-hours plan loading
and readiness warnings. All valid selected plans are retained. Configured market-cap,
implied market-cap and 900K/4x premarket-volume stock-eligibility filters were
removed for every ticker in v1.59.
The separate regular-minute and Bookmap executed-liquidity rules remain.

An **Entry check** window opens automatically on live plugin load and chart
attachment. It includes the whole selected watchlist, refreshes as history/account
data arrive, and shows common/long/short blocks plus current market/breakout
price-area, target-side, stop, quote and action requirements. Reopen it from
**Entry Check** in the Trade window. It makes no broker requests. Known retest and
Bookmap liquidity blocks are included, while future price/size, keyboard focus,
queue capacity, connectivity and broker outcomes are explicitly listed as checks
that depend on the action submitted. Missing secrets produce an unavailable notice.

## Historical: why META was blocked on December 8 before v1.59

Local log: `%USERPROFILE%/bmtrader/logs/bmtrader-2026-12-08.log`.

| Time | Recorded result |
| --- | --- |
| 05:57:39.072 | Startup warning: `Entry blocked: premarket shares below 0.9M and 4x prior average` |
| 06:11:38.947, 06:13:02.579 | Same startup warning again |
| 06:32:38.288 | Entry blocked by that startup eligibility reason; no broker requests attempted |
| 06:36:38.162 | Same |
| 06:36:53.227 | Same |
| 06:37:11.350 | Same |

The former rule passed if **either** premarket shares were at least **900,000** or they were
at least **4 times the previous premarket share average**. The relative pass
required a finite, positive average. Only AMD, MU and TSLA bypassed this volume
rule. META did not. This was not the Target Override reason that blocked TSLA
on December 7, and not a Schwab rejection.

This condition was known about 35 minutes before the first blocked attempt.
The runtime issued notifications, but they went to the short rolling Logs feed
and optional alert sound. The entry controls continued to look usable. There was
no persistent startup-eligibility warning beside them. That is the visibility gap
addressed by the new panel.

The startup eligibility check reads Massive **30-minute historical aggregates**
over a 20-calendar-day request window. `PremarketVolume` takes the latest date
present as the current comparison day and averages earlier dates present. The
actual compared share total and average were not included in today's warning.
Therefore the logs prove the recorded failure, but do not preserve the exact two
inputs needed to independently reproduce its numerical comparison.
The v1.58 change added comparison diagnostics; v1.59 retires the comparison entirely.

The separate, frequently logged `Premarket threshold ... shares=...; size=...`
is a **different** calculation: combined Schwab/Massive minute history, excluding
average-price reports, used for the Bookmap executed-size requirement. It is not
the exact input to startup eligibility. The two should not be conflated.

The former rule also had a freshness limitation: the startup result was saved when
history loaded. The configuration refresh reused that history, so an earlier failure
could persist as premarket volume grew. Version 1.59 removes this volume check and
its stale-snapshot block. The logs do not establish whether META would have passed with
a complete, refreshed premarket snapshot at the open.

The **Bookmap executed-liquidity** requirement ends at 09:35 ET / 06:35 Pacific.
The former **startup premarket-volume** rule and **regular-session minute volume/dollar**
rule did not share that cutoff. This explains why attempting again after 06:35
did not remove META's recorded blocker.

## Standing conditions available before clicking

| Blocker | Actual rule / scope |
| --- | --- |
| Missing runtime/account/history | Native trading must initialize, load account/state/configuration and publish execution inputs. Missing secrets can leave the addon inactive. History loading/failure leaves startup eligibility pending. |
| Unsupported configuration/profile | Supported equity profiles are `schwab` and `momentumSimple`. Malformed configuration or an unavailable configuration/state service can prevent initialization or plan refresh. |
| Missing/invalid selected plan | Symbol must have a selected valid plan. Required fields include prior close, positive ATR, long/short objects, and an allowed tradebook/reason for each enabled direction. Invalid entry-area or final-target structures invalidate the plan. Extended-hours manual controls have a separate path. |
| Range-bound setup invalidated | If a range-bound plan and daily history exist, the previous consolidation area must be valid. Any of the last three daily candles opening inside the area and closing outside it invalidates the setup. Empty daily history bypasses this specific validation. |
| Disabled/unavailable direction | There must be an enabled supported entry tradebook for that side. Buttons can select an explicit tradebook; directional hotkeys may require an unambiguous choice. |
| No entry areas | Empty or missing per-direction `entryAreas` block that direction. A proposed entry must lie inclusively inside at least one interval. Setup support/resistance is not a fallback. |
| Daily maximum loss | Normal entries stop when realized account P&L is negative and loss is at least `dailyMaxLoss`. Default local policy: $4,000. |
| Existing-position risk budget | Normal same-direction entries need sizing inputs and at least 0.1R remaining under `maxRiskMultipleWithExistingPosition` (default 1.2R). At least 1R available uses multiplier 1; 0.1R–under 1R uses 0.1. Smaller requested buttons do not bypass this gate. |
| Target Override direction lock | Override/U, or ordinary Flatten/F when active target commitments trigger the override, locks new exposure in that symbol/direction for the Eastern trading day. Lock is persisted. Flatten Eligible does not create it. |
| Mandatory retest | `waitForBidRetest=yes` blocks long wall-reversal entries until satisfied; `waitForOfferRetest=yes` does the same for shorts. `warning` is advisory, `no` does not require it. |

The new Trade-window panel persistently shows startup, runtime/history, missing
plan/areas, disabled direction, daily loss, normal-add risk budget and direction
lock state, pending broker reconciliation/account-refresh blocks, Bookmap liquidity
and mandatory retest status. It
does not claim every eventual order is executable. A warning appears when the
plugin loads the selected stock's data; the plugin cannot evaluate a stock before
it has its plan/history or before the runtime has started.

## Two independent live liquidity gates

1. **Regular-session minute volume/dollars (`Liquidity.java`).** There must be at
   least one regular-session minute bucket. The largest observed minute volume
   (including the current partial minute) must be at least **250K shares** and at
   least the **last premarket minute's shares**. Let `D` be that minute volume ×
   current price and `C` be configured market cap in millions × 1,000.
   Full scale is reached when `D > min($20M, C)`, volume > 1M shares, or volume >
   10× the last premarket minute. Otherwise the first regular minute allows 0.35
   scale if `D > $10M` or `D > C`; later minutes allow `D / $20M` if `D > $10M`,
   otherwise 0.35 if `D > C`. Failure leaves scale zero and blocks normal entries.
   Once full scale is reached, it stays at full scale for that market-state
   instance. A later low-volume adjustment can halve sizing; it is not itself a
   prohibition. This gate does **not** switch off at 09:35 ET.
2. **Bookmap executed-size evidence (`BookmapSizeCap.java`).** Current build uses
   **STRICT** mode before 09:35 ET. The current session and healthy, complete
   evidence must be available. Either one executed wall episode/single historical
   print or the best same-side two-second accumulation must reach the required
   shares. Each contributor to the two-second sum must execute at least 8% of the
   requirement. Requirement = `5000 × sqrt(premarket shares / 1M)`, clamped to
   2K–40K and rounded to nearest 500; unavailable premarket volume defaults to 5K.
   Missing session, loading history, unhealthy processing, invalid inputs, or
   insufficient qualifying fills block. Canceled displayed size does not count.
   It switches off at 09:35 ET. Exits are not restricted by this entry gate.

The source also supports programmer-selected PROPORTIONAL and NORMAL_1R modes,
but these are **not active** in this build. They can reject missing risk inputs
or reduce available risk to zero/no whole shares after reserving existing and
pending risk. PROPORTIONAL also uses the 09:35 cutoff; NORMAL_1R retains a 1R
ceiling without requiring qualifying fills.

## Conditions that depend on the requested order or UI action

- **Human stop:** every opening action needs hover + Z for the same symbol,
  selected less than 30 seconds ago and not used or reserved by another opening.
  Changing/clearing it while a command is queued or before submission invalidates
  the old claim. Queued opening commands also expire after 30 seconds. Stops must
  be below long entries / above short entries. Automatic widening is disabled.
  Flat chart digits 1–5 select the hovered stop as part of their action.
- **Invalid prices/units:** missing/nonpositive entry or stop, invalid custom
  input, unsupported price units, or unusable action/side combinations can fail
  command preparation. Market-order price estimates use the executable quote;
  the quote-adjusted entry must also remain in an allowed entry area.
- **Invalid method/tradebook:** unsupported/disabled tradebook, side mismatch,
  unconfigured fixed-share method, or ambiguous/no tradebook for a directional
  key. Fixed-share choices must be whole counts ≥10 and within supported bounds.
- **Chart digits:** flat entries require no position, no exit pairs and no pending
  entry; a configured corresponding share button and one enabled tradebook for
  the inferred side; positive bid/ask with bid < ask; and a hovered stop outside
  the spread. When held, digit keys manage exits instead of opening a fresh trade.
- **Target brackets:** protective exit children must exist. Reserved targets need
  a new bracket for a new position, enough shares for ten partials, valid original
  entry/stop, profitable target levels and valid momentum target prices. A target
  now behind the proposed entry can reject a previously valid configured plan.
- **Sizing inputs:** missing/nonfinite risk, multiplier, buying-power input,
  existing-position risk or pending-order risk can prevent a plan. An estimated
  buying-power shortfall alone is advisory: risk-sized orders can be halved and
  sent for broker decision. Fixed-share methods skip that halving. It is not a
  guaranteed local buying-power prohibition.
- **Inconsistent exposure/orders:** workflows reject mismatched exit sides,
  inconsistent OCO legs, closing quantities exceeding the position, duplicate
  order IDs within a plan, or missing state needed for their chosen operation.
- **UI keyboard routing:** keyboard events disabled, editor focus/consumed events,
  no chart instrument/hover price, or no configured method can cause the hotkey
  to be ignored before it reaches the executor. **Chart B/S entry keys stop at
  10:00 ET / 07:00 Pacific**. That cutoff is specific to those keys; it does not
  apply to entry buttons or flat digit-entry keys.
- **Wrong controls/session:** with manual extended-hours trading enabled during
  its session, normal trading actions are blocked in favor of its separate limit
  controls. E/R/V native commands are disabled. Legacy core-plan updates are
  rejected in favor of finalTargets and Target Override.

## Adds/reloads and Swap have different paths

**Add Partial 1/2 (A):** entry area and valid selected stop still apply. The
runtime needs reload direction, trade state, positive partial count/quantity and
a usable target. Unless the existing same-direction position risk is below
`allowAddIfBelow` (default $1,000), it also checks startup setup eligibility,
attendance, realized loss plus current risk against the daily limit, added plus
pending risk against the remaining daily-loss budget, total position/add risk
against **52% of the daily limit**, and `needs_tighten` stop-discipline status.
The below-threshold exception returns early from those partial checks; attendance
is still checked afterward. Entry areas, selected stops, Bookmap liquidity,
Target Override and execution safeguards still apply. This is not identical to
clicking a normal entry button while holding a position.

**Swap (W):** requires an existing position and captured active base plan. A
pending same-direction entry requires at least two exit pairs for that branch.
Otherwise day range, direction state, original quantity and risk dollars must be
available, and the reentry passes area/stop/target/liquidity/direction-lock checks.
It does **not** call the normal global entry checker, so it does not apply that
checker's startup, daily-loss or regular-minute liquidity gates. This is a scope
difference in the current code, not a recommended way around a block.

## Transient execution and broker failures

- An earlier opening POST has an unknown outcome and is awaiting an unambiguous
  matching broker order: another opening is blocked. An unconfirmed market close
  similarly blocks new POST actions. Reconciliation is attempted before commands.
- Where Bookmap capping applies, another capped entry can wait for a broker
  account refresh after the previous one. A fresh account observation clears it.
- Preparation can fail because required broker account/orders/token reads fail,
  return malformed/incomplete data, or are under HTTP 429 read backoff. OAuth
  configuration/token refresh failures can also stop preparation.
- Command capacity exhausted, symbol queue full, executor stopped or worker/broker
  request capacity unavailable. Urgent cancel/flatten or risk-management commands
  can supersede queued entries. Interrupted execution or an earlier failed stage
  can prevent later requests in a multi-stage plan.
- A direction lock or stop freshness check can fail again immediately before
  dispatch, even after the plan was constructed.
- HTTP/network exceptions, timeouts and broker rejections can prevent execution.
  Missing/expired token at the low-level executor is a warning, not an additional
  permanent entry lock; runtime token publication/refresh may fail earlier.
  Schwab's possible rejection messages are external and not a finite plugin rule
  list. The logs distinguish acknowledged, rejected and unknown outcomes.

## Manual extended-hours orders

This path does not use the normal startup-volume/global entry checker. It has
its own requirements: enabled manual trading, active runtime and weekday
**07:00–09:28 or 16:00–20:00 ET** session; valid symbol/action, positive whole
quantity, supported positive limit price or offset strictly between 0% and 100%,
and usable live bid/ask when the chosen action needs quotes. Hover + L also needs
manual mode and shares entered for that chart and a price away from the midpoint.

It can also block when a previous per-symbol action is running, a local stop has
triggered and is exiting, an earlier broker outcome remains unresolved,
incompatible/opposing working orders exist, requested closing shares exceed
unreserved holdings, cancellations are not confirmed, or working orders remain.
Order moves additionally require a still-working manual limit with valid ID,
consistent fills and position direction, no external replacement, and compatible
other orders. A reserved-target new position must use a regular-session bracket;
Target Override direction locks apply to extended-hours openings too.

## Exits and adjustments can also be restricted

Reserved target partials can reject early discretionary exits or target/stop
changes under `TargetCommitment` (85% target-progress thresholds, target-price
preservation and stop limits). Missing/mixed fill lineage keeps the affected
partials protected. Some controls skip ineligible partials and can submit no
requests when none qualify. Flatten Eligible intentionally leaves those shares.
Ordinary Flatten can create the daily entry direction lock described above.
Extended-hours discretionary closes of reserved shares require Target Override.

Other management guards include no position/exit pairs, missing current price,
unsupported exit rules, unsplit orders for a partial-only action, invalid partial
index/count, missing stop/limit legs or prices, wrong-side exits and excessive
closing quantities. The older `CoreTargetExitRules` class still exists, but the
native runtime disables that legacy core rule; it is not today's entry blocker.

## Owning sources

- `core/marketdata/{StartupEligibility,Eligibility,PremarketVolume,Liquidity}.java`
- `core/configuration/{TradingConfig,EntryAreas}.java`
- `core/controllers/{EntryRulesChecker,EntryHandler,ExtendedEntryRules,ExtendedHandler,OrderFlow,BookmapSizeCap,SelectedStop,HoverShareEntry,TargetCommitment,TargetPartials,Handler}.java`
- `runtime/{TradingRuntime,PremarketTrading,OpeningReconciliation,SymbolCommandQueue}.java`
- `MiniViteApp.java`, `libraries/broker/schwab/{Api,OAuth,AccountProjection}.java`
- Bookmap adapter: `PremarketSizeThreshold.java`, `SignalWebSocketServer.java`,
  `pricelines/ChartHoverHotkeyHandler.java`, `tradebuttons/TradeButtonWindow.java`.

The engine paths above are relative to
`src/main/java/com/bookmap/plugin/rong/miniviteapp/`; Bookmap adapter paths are
relative to `src/main/java/com/bookmap/plugin/rong/`.
