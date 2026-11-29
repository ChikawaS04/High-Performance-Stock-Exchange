/**
 * The settings view shell (P21-4, extracted from the price chart's settings view):
 * one component for the chart settings view (ChartSettingsPopup) and the main
 * Settings view (MainSettingsView). DESIGN_SYSTEM.md §10 settings view exception and
 * §11.4.
 *
 * Placement. Rendered into document.body and centred in the viewport, so a floating
 * window can never clip it. It sits above floating windows (z 350 backdrop, 360
 * dialog), below toasts (370) and the FieldMenu list portal (400). No scrim and no
 * blur: the terminal stays fully visible and live behind it. A transparent backdrop
 * catches an outside click to close; the × and Done close it too.
 *
 * Escape (capture phase, stopped there so a floating window behind never also
 * closes): with a FieldMenu list open it is left to the FieldMenu, which consumes it;
 * otherwise the view's onEscapeInner gets it first (a colour palette, a confirmation),
 * and only when that has nothing open does the view close.
 *
 * Layout: a fixed header, a body of two panes (the folder tree on the left, the
 * breadcrumb and the selected folder's content on the right) and a fixed footer
 * (the view's own left-hand action, then Done). Only the tree and the content scroll
 * (.term-scroll). A parent folder lists its subfolders as entries unless the view
 * renders something else for it; a leaf shows what the view renders.
 *
 * Focus moves to the current folder's tree button on open (with focusCrumbFallback,
 * to the current crumb when the folder has no tree button: the root); the opener
 * returns it on close. One settings view is open at a time (settingsViewSlot): opening one closes
 * the other. There is no focus trap.
 *
 * Dragging: the header is the handle. A press on it (not on the ×) moves the view with
 * the pointer, clamped so the whole view stays inside the viewport, and a window
 * resize clamps it again. Every open starts centred; the offset is not remembered.
 *
 * Test ids carry `testIdPrefix` (`pc` for the chart view, `sv` for the main view):
 * `<p>-settings`, `<p>-settings-backdrop`, `-head`, `-close`, `-tree`, `-crumbs`,
 * `-content`, `-done`, `<p>-folder-<path>`, `<p>-entry-<path>`, `<p>-crumb-<i>`.
 */

import { useEffect, useRef, useState } from "react";
import type { PointerEvent as ReactPointerEvent, ReactNode } from "react";
import { createPortal } from "react-dom";

import { crumbs, flatten, resolveFolder } from "../settings/folderTree";
import type { ViewFolder } from "../settings/folderTree";
import { claimSettingsView } from "../settings/settingsViewSlot";
import { PaletteLayerContext } from "./ColorPalette";

/** A folder path as a test id fragment: "display/candles" -> "display-candles", "" -> "root". */
export function folderTestId(path: string): string {
    return path === "" ? "root" : path.replace(/\//g, "-");
}

export interface Offset {
    readonly x: number;
    readonly y: number;
}

/**
 * Clamp a drag offset so a view whose centred rect is `base` stays inside a viewport
 * of `vw` x `vh`. A view larger than the viewport on an axis stays centred on it.
 */
export function clampOffset(
    want: Offset,
    base: { readonly left: number; readonly top: number; readonly width: number; readonly height: number },
    vw: number,
    vh: number,
): Offset {
    const axis = (d: number, start: number, size: number, room: number): number => {
        if (size >= room) return 0;
        return Math.min(room - size - start, Math.max(-start, d));
    };
    return { x: axis(want.x, base.left, base.width, vw), y: axis(want.y, base.top, base.height, vh) };
}

export interface SettingsViewShellProps<F extends ViewFolder> {
    /** Test-id prefix: "pc" (chart view) or "sv" (main view). */
    readonly testIdPrefix: string;
    /** Header title and the dialog's aria-label. */
    readonly title: string;
    readonly dialogClassName: string;
    /** The chart view's data-surface attribute. */
    readonly dataSurface?: string;
    readonly tree: F;
    /** The selected folder path (resolved to the nearest folder in the tree). */
    readonly path: string;
    readonly onNavigate: (path: string) => void;
    /** A tree button's test id when it is not `<p>-folder-<path>`. */
    readonly treeTestId?: (f: F) => string | undefined;
    /** The dim summary on a parent's entry ("2 on", a dim note), or null. */
    readonly entrySummary: (f: F) => string | null;
    /** The selected folder's content, or null to list its subfolders as entries. */
    readonly renderContent: (f: F) => ReactNode | null;
    /** The footer's left-hand text button. */
    readonly footerLeft: ReactNode;
    /** Escape for something open inside the view: true when it consumed the key. */
    readonly onEscapeInner?: () => boolean;
    readonly onClose: () => void;
    /**
     * Opened at a folder with no tree button (the root, where the main Settings view
     * first opens), focus moves to the current crumb instead. The chart view leaves it
     * off, so its focus behaviour is exactly as before.
     */
    readonly focusCrumbFallback?: boolean;
}

export function SettingsViewShell<F extends ViewFolder>({
    testIdPrefix: p,
    title,
    dialogClassName,
    dataSurface,
    tree,
    path,
    onNavigate,
    treeTestId,
    entrySummary,
    renderContent,
    footerLeft,
    onEscapeInner,
    onClose,
    focusCrumbFallback = false,
}: SettingsViewShellProps<F>) {
    const [layer, setLayer] = useState<HTMLDivElement | null>(null);
    const treeRef = useRef<HTMLDivElement>(null);
    const dialogRef = useRef<HTMLDivElement>(null);
    const [offset, setOffset] = useState<Offset>({ x: 0, y: 0 });
    const offsetRef = useRef(offset);
    offsetRef.current = offset;
    const drag = useRef<{ readonly px: number; readonly py: number; readonly from: Offset } | null>(null);

    /** The view's centred rect: its current rect less the drag offset. */
    const centredRect = () => {
        const r = dialogRef.current!.getBoundingClientRect();
        const o = offsetRef.current;
        return { left: r.left - o.x, top: r.top - o.y, width: r.width, height: r.height };
    };
    const onHeadDown = (e: ReactPointerEvent<HTMLDivElement>): void => {
        if (e.button !== 0 || (e.target as Element).closest(".settings-pop__x") !== null) return;
        e.preventDefault();
        e.currentTarget.setPointerCapture?.(e.pointerId);
        drag.current = { px: e.clientX, py: e.clientY, from: offsetRef.current };
    };
    const onHeadMove = (e: ReactPointerEvent<HTMLDivElement>): void => {
        const d = drag.current;
        if (d === null || dialogRef.current === null) return;
        const want = { x: d.from.x + e.clientX - d.px, y: d.from.y + e.clientY - d.py };
        setOffset(clampOffset(want, centredRect(), window.innerWidth, window.innerHeight));
    };
    const onHeadUp = (e: ReactPointerEvent<HTMLDivElement>): void => {
        if (drag.current === null) return;
        drag.current = null;
        e.currentTarget.releasePointerCapture?.(e.pointerId);
    };
    // A smaller window must never push the view off screen.
    useEffect(() => {
        const onResize = (): void => {
            if (dialogRef.current === null) return;
            setOffset((o) => clampOffset(o, centredRect(), window.innerWidth, window.innerHeight));
        };
        window.addEventListener("resize", onResize);
        return () => window.removeEventListener("resize", onResize);
    }, []);

    const current = resolveFolder(tree, path);
    const trail = crumbs(tree, current.path);

    // Escape: the innermost open thing first, and never the floating window behind.
    const innerRef = useRef(onEscapeInner);
    innerRef.current = onEscapeInner;
    const closeRef = useRef(onClose);
    closeRef.current = onClose;
    useEffect(() => {
        const onKey = (e: KeyboardEvent): void => {
            if (e.key !== "Escape") return;
            // An open FieldMenu list (a parameter combobox, a pick-list) closes itself and
            // consumes the key, so the view and the window behind stay open.
            if (document.querySelector(".field-menu__menu--portal") !== null) return;
            e.stopPropagation();
            if (innerRef.current?.() === true) return;
            closeRef.current();
        };
        document.addEventListener("keydown", onKey, true);
        return () => document.removeEventListener("keydown", onKey, true);
    }, []);

    // One settings view at a time: claiming the slot closes the other view first (its
    // opener may move focus back to its own entry point), then focus moves into this
    // view: the current folder's tree button.
    useEffect(() => {
        const close = (): void => closeRef.current();
        const release = claimSettingsView(close);
        const btn =
            treeRef.current?.querySelector<HTMLButtonElement>('[aria-current="true"]') ??
            (focusCrumbFallback ? dialogRef.current?.querySelector<HTMLButtonElement>('.settings-view__crumb[aria-current="page"]') : null);
        btn?.focus();
        return release;
    }, []);

    /** A parent folder's listing: its subfolders as entries. */
    const entries = (f: F) => (
        <div className="settings-view__entries" role="list">
            {(f.children as readonly F[]).map((c) => {
                const summary = entrySummary(c);
                return (
                    <div key={c.path} role="listitem">
                        <button
                            type="button"
                            className={c.dim ? "settings-view__entry settings-view__entry--dim" : "settings-view__entry"}
                            data-testid={`${p}-entry-${folderTestId(c.path)}`}
                            onClick={() => onNavigate(c.path)}
                        >
                            <span className="settings-view__entry-name">{c.label}</span>
                            {summary !== null ? <span className="settings-pop__note settings-view__entry-note">{summary}</span> : null}
                            <span className="settings-view__entry-caret" aria-hidden="true">
                                {"▸"}
                            </span>
                        </button>
                    </div>
                );
            })}
        </div>
    );

    const inTrail = (q: string): boolean => trail.some((t) => t.path === q);
    const rendered = renderContent(current);

    return createPortal(
        <>
            <div className="settings-pop__backdrop settings-pop__backdrop--view" data-testid={`${p}-settings-backdrop`} onClick={onClose} />
            <div
                className={dialogClassName}
                role="dialog"
                aria-label={title}
                data-testid={`${p}-settings`}
                data-surface={dataSurface}
                ref={dialogRef}
                style={offset.x === 0 && offset.y === 0 ? undefined : { transform: `translate(${offset.x}px, ${offset.y}px)` }}
            >
                <div
                    className="settings-pop__head"
                    data-testid={`${p}-settings-head`}
                    onPointerDown={onHeadDown}
                    onPointerMove={onHeadMove}
                    onPointerUp={onHeadUp}
                    onPointerCancel={onHeadUp}
                >
                    <span className="settings-pop__title">{title}</span>
                    <button type="button" className="settings-pop__x" aria-label="Close" data-testid={`${p}-settings-close`} onClick={onClose}>
                        {"×"}
                    </button>
                </div>

                <div className="settings-view__body">
                    <nav className="settings-view__tree term-scroll" aria-label="Settings folders" data-testid={`${p}-settings-tree`} ref={treeRef}>
                        {flatten(tree).map(({ folder: f, depth }) => {
                            const selected = f.path === current.path;
                            const cls = [
                                "settings-view__node",
                                depth > 0 ? "settings-view__node--sub" : "",
                                depth > 1 ? "settings-view__node--sub2" : "",
                                selected ? "settings-view__node--on" : "",
                                !selected && inTrail(f.path) ? "settings-view__node--trail" : "",
                                f.dim ? "settings-view__node--dim" : "",
                            ]
                                .filter((c) => c !== "")
                                .join(" ");
                            return (
                                <button
                                    key={f.path}
                                    type="button"
                                    className={cls}
                                    aria-current={selected ? "true" : undefined}
                                    data-testid={treeTestId?.(f) ?? `${p}-folder-${folderTestId(f.path)}`}
                                    onClick={() => onNavigate(f.path)}
                                >
                                    {f.label}
                                </button>
                            );
                        })}
                    </nav>

                    <div className="settings-view__main">
                        <nav className="settings-view__crumbs" aria-label="Breadcrumb" data-testid={`${p}-settings-crumbs`}>
                            {trail.map((f, i) => (
                                <span key={f.path} className="settings-view__crumb-item">
                                    {i > 0 ? (
                                        <span className="settings-view__sep" aria-hidden="true">
                                            {"›"}
                                        </span>
                                    ) : null}
                                    <button
                                        type="button"
                                        className={i === trail.length - 1 ? "settings-view__crumb settings-view__crumb--on" : "settings-view__crumb"}
                                        aria-current={i === trail.length - 1 ? "page" : undefined}
                                        data-testid={`${p}-crumb-${i}`}
                                        onClick={() => onNavigate(f.path)}
                                    >
                                        {f.label}
                                    </button>
                                </span>
                            ))}
                        </nav>
                        <div className="settings-view__content term-scroll" data-testid={`${p}-settings-content`} data-folder={current.path}>
                            <PaletteLayerContext.Provider value={layer}>{rendered ?? entries(current)}</PaletteLayerContext.Provider>
                        </div>
                    </div>
                </div>

                <div className="settings-pop__foot settings-pop__foot--split">
                    {footerLeft}
                    <button type="button" className="settings-pop__done" onClick={onClose} data-testid={`${p}-settings-done`}>
                        Done
                    </button>
                </div>

                {/* The palette layer: palettes render here, outside the scrolling pane. */}
                <div className="settings-view__layer" ref={setLayer} />
            </div>
        </>,
        document.body,
    );
}
