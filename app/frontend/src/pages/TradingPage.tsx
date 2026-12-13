/**
 * Trading terminal page (extracted from App in P10-3).
 *
 * A presentational consumer of the shared reducer state and the order / cancel
 * handlers owned by App. No encoder or ClOrdId logic lives here: App remains the
 * sole call site of nextClOrdId and the frame builders. The ticket redesign dropped
 * its Order ID readout, so the page no longer receives or forwards the display-only
 * clOrdIdPreview.
 *
 * The entryRef seam (OrderEntryHandle via forwardRef / useImperativeHandle) and the
 * click-to-ticket prefill relocate here verbatim from the pre-P10 App: a depth-curve
 * click calls entryRef.current?.setPrice(pricePx) with no intermediate state. The
 * FIX inspector open / close flag is likewise page-local.
 *
 * Because useOrderBook lives above the router in App, leaving and returning to this
 * route remounts the page: the socket and reducer state survive (that is the load-
 * bearing routing guarantee), but this page's own local UI state resets, which is
 * within the P10 decision. That covers the inspector open flag here and transient
 * state held inside the panels (open popups, a half-typed ticket). Since the UI
 * polish pass (D10) the panels' display settings (the depth selector, the tape's
 * levels and time units, the blotter filter, chart options) persist through the
 * shared settings hook, so they survive the remount.
 *
 * P14-6: onSubmitOrder now carries the ticket's resolved OrderIntent (decision H).
 * The page only forwards it to OrderEntry, so the change is a pure type widening.
 *
 * Blotter TWS rework (2026-10): the blotter panel now renders only OpenOrders, which
 * owns its own ORDERS header band and the Cancel-by-ID flow (a header dropdown ->
 * popup). The old loose "Open orders" / "Cancel by ID" headings and the always-
 * visible CancelTicket section are gone; the blotter fills the panel. The cancel-by-
 * id route is unchanged: OpenOrders emits the same onCancelOrder the per-row cancel
 * uses. OpenOrders takes disabled while the socket is down, as the ticket did.
 *
 * Tape TWS rework (2026-10): the trade tape now owns its own TRADES header band and
 * settings gear (the standard §11 gear + popup), so the loose "Trades" panel heading
 * is gone, matching the blotter. The panel wrapper just mounts the card.
 *
 * P23-5: the Book Reader's L3 view reaches DepthLadder as props, which still owns no
 * socket and reads no EXEC (P23-0 F25): the L3 view the hook publishes, the set of
 * this terminal's working-order refs (derived here from myOrders, memoised on it),
 * and the hook's acquire, which DepthLadder calls while it is set to L3.
 */

import { useEffect, useMemo, useRef, useState } from "react";

import type { AppState } from "../state/reducer";
import { buildOwnExecutions } from "../ownExecutions";
import { ownL3Refs, type L3View } from "../l3View";
import { buildExecutionQuality } from "../executionQuality";
import type { OrderIntent } from "../protocol/messages";

import { DepthLadder } from "../components/DepthLadder";
import { DepthCurve } from "../components/DepthCurve";
import { DepthChartOverlay } from "../components/DepthChartOverlay";
import { PriceChartOverlay } from "../components/PriceChartOverlay";
import { TradeTape } from "../components/TradeTape";
import { OrderEntry } from "../components/OrderEntry";
import type { OrderEntryHandle } from "../components/OrderEntry";
import { OpenOrders } from "../components/OpenOrders";
import { FixInspector } from "../components/FixInspector";
import { PAGE_NAMES } from "../documentTitle";
import { useDocumentTitle } from "../useDocumentTitle";
import { isFront, raise, remove, windowZ } from "../windowStack";
import type { WindowStack } from "../windowStack";

export interface TradingPageProps {
    readonly state: AppState;
    readonly openPx?: number;
    readonly onSubmitOrder: (intent: OrderIntent) => void;
    readonly onCancelOrder: (origClOrdId: number) => void;
    readonly priceOverlayOpen: boolean;
    readonly onClosePriceOverlay: () => void;
    /** Drag to reprice in the floating chart (P18-4); absent, order lines are not draggable. */
    readonly onReprice?: (origClOrdId: number, newPx: number) => void;
    /** Orders with a reprice in flight, which cannot be dragged (P18-5). */
    readonly repricing?: readonly number[];
    /** The L3 view for the Book Reader (P23-5); absent, L3 shows the L2 fallback. */
    readonly l3?: L3View;
    /** Wants the L3 channel until the returned release is called (P23-5). */
    readonly onL3Want?: () => () => void;
}

export function TradingPage({
    state,
    openPx,
    onSubmitOrder,
    onCancelOrder,
    priceOverlayOpen,
    onClosePriceOverlay,
    onReprice,
    repricing,
    l3,
    onL3Want,
}: TradingPageProps) {
    useDocumentTitle(PAGE_NAMES.trading);
    const connected = state.connection === "open";
    // P18-2: the one own-execution model (P18 D1) feeds the floating chart's overlays.
    const own = buildOwnExecutions(state);
    const ownRefs = useMemo(() => ownL3Refs(state.myOrders), [state.myOrders]);
    const [inspectorOpen, setInspectorOpen] = useState(false);
    const [depthMaxed, setDepthMaxed] = useState(false);
    const entryRef = useRef<OrderEntryHandle>(null);

    // Front-to-back order of the open floating windows (§14): opening a window or
    // pressing anywhere in it brings it to the front. Not persisted (§13). The price
    // window's open state lives in App, so arriving through "View in trading" mounts
    // this page with it already open and in front.
    const [stack, setStack] = useState<WindowStack>(() => (priceOverlayOpen ? ["price"] : []));
    useEffect(() => {
        setStack((s) => (priceOverlayOpen ? raise(s, "price") : remove(s, "price")));
    }, [priceOverlayOpen]);
    const openDepth = (): void => {
        setDepthMaxed(true);
        setStack((s) => raise(s, "depth"));
    };
    const closeDepth = (): void => {
        setDepthMaxed(false);
        setStack((s) => remove(s, "depth"));
    };

    return (
        <>
            <div className="toolbar">
                <button
                    type="button"
                    className="toolbar__inspector-btn"
                    data-testid="open-fix-inspector"
                    onClick={() => setInspectorOpen(true)}
                >
                    <svg viewBox="0 0 24 24" aria-hidden="true">
                        <path fill="currentColor" d="M4 5h16v2H4zm0 6h16v2H4zm0 6h10v2H4z" />
                    </svg>
                    FIX inspector
                </button>
            </div>

            <main className="workspace">
                <section
                    tabIndex={-1}
                    className={`panel panel--ladder${connected ? "" : " panel--stale"}`}
                    aria-label="Order book"
                >
                    <DepthLadder
                        book={state.book}
                        lastPx={state.tape.length > 0 ? state.tape[0].pricePx : -1}
                        l3={l3}
                        ownRefs={ownRefs}
                        onL3Want={onL3Want}
                    />
                </section>

                <div className="workspace__col">
                    <section
                        tabIndex={-1}
                        className={`panel panel--depthchart${connected ? "" : " panel--stale"}`}
                        aria-label="Depth chart"
                    >
                        <div className="depth-chart__head">
                            <span className="depth-chart__panel-title">Depth Chart</span>
                            <button
                                type="button"
                                className="depth-chart__maximize"
                                data-testid="depth-chart-maximize"
                                onClick={openDepth}
                                aria-label="Maximize depth chart"
                            >
                                <svg viewBox="0 0 24 24" width="14" height="14" aria-hidden="true">
                                    <path
                                        fill="none"
                                        stroke="currentColor"
                                        strokeWidth="2"
                                        strokeLinecap="round"
                                        strokeLinejoin="round"
                                        d="M4 9V4h5M20 9V4h-5M4 15v5h5M20 15v5h-5"
                                    />
                                </svg>
                            </button>
                        </div>
                        <DepthCurve
                            book={state.book}
                            onPriceSelect={(pricePx) => entryRef.current?.setPrice(pricePx)}
                            variant="compact"
                        />
                    </section>

                    <section tabIndex={-1} className="panel panel--tape" aria-label="Trade tape">
                        <TradeTape tape={state.tape} />
                    </section>
                </div>

                <div className="workspace__col">
                    <section tabIndex={-1} className="panel panel--entry" aria-label="Order entry">
                        <OrderEntry
                            ref={entryRef}
                            onSubmit={onSubmitOrder}
                            disabled={!connected}
                            bestBidPx={state.book.bestBid}
                            bestAskPx={state.book.bestAsk}
                        />
                    </section>

                    <section tabIndex={-1} className="panel panel--blotter" aria-label="Order blotter">
                        <OpenOrders
                            executions={buildExecutionQuality(state.myOrders)}
                            orders={state.myOrders}
                            marketOrders={state.marketOrders}
                            onCancel={onCancelOrder}
                            disabled={!connected}
                        />
                    </section>
                </div>
            </main>

            <DepthChartOverlay
                open={depthMaxed}
                onClose={closeDepth}
                book={state.book}
                zIndex={windowZ(stack, "depth")}
                inactive={!isFront(stack, "depth")}
                onActivate={() => setStack((s) => raise(s, "depth"))}
                onPriceSelect={(pricePx) => entryRef.current?.setPrice(pricePx)}
            />

            <PriceChartOverlay
                open={priceOverlayOpen}
                onClose={onClosePriceOverlay}
                tape={state.tape}
                bars={state.bars}
                fills={own.fills}
                working={own.working}
                bestBid={state.book.bestBid}
                bestAsk={state.book.bestAsk}
                onReprice={onReprice}
                quotes={state.quotes}
                quoteBars={state.quoteBars}
                repricing={repricing}
                sessionOpenPx={state.sessionOpenPx}
                openPx={openPx}
                zIndex={windowZ(stack, "price")}
                inactive={!isFront(stack, "price")}
                onActivate={() => setStack((s) => raise(s, "price"))}
            />

            <FixInspector
                entries={state.inspectorLog}
                open={inspectorOpen}
                onClose={() => setInspectorOpen(false)}
            />
        </>
    );
}
