/**
 * The main Settings view's Reset to defaults confirmation (P21-4, D9): the §10
 * confirmation popup on its scrim, above the settings view (z 380, between toasts at
 * 370 and the FieldMenu portal at 400; the topmost order confirmations at 1000 stay
 * above it). It names the scope ("Reset Charts › Charts page to defaults?").
 *
 * Only a click of Confirm Reset acts. The ×, a click on the scrim and Escape close it
 * without acting; Escape reaches it through the settings view's own Escape handler,
 * which closes this popup first and leaves the view open. Enter never confirms (§10):
 * a focused button's default activation is stopped. Focus moves into the popup (the
 * dialog itself, never the primary action) on open.
 */

import { useEffect, useRef } from "react";
import { createPortal } from "react-dom";

export interface ResetConfirmProps {
    /** The question, naming the scope. */
    readonly message: string;
    readonly onConfirm: () => void;
    readonly onClose: () => void;
}

export function ResetConfirm({ message, onConfirm, onClose }: ResetConfirmProps) {
    const dialogRef = useRef<HTMLDivElement>(null);
    useEffect(() => {
        dialogRef.current?.focus();
    }, []);

    return createPortal(
        <div
            className="cxid-overlay cxid-overlay--over-view"
            data-testid="sv-reset-overlay"
            onMouseDown={(e) => {
                if (e.target === e.currentTarget) onClose();
            }}
        >
            <div
                className="cxid-modal"
                role="dialog"
                aria-modal="true"
                aria-labelledby="sv-reset-title"
                data-testid="sv-reset-confirm"
                tabIndex={-1}
                ref={dialogRef}
                onKeyDown={(e) => {
                    // Enter never confirms (§10): stop a focused button's default activation.
                    if (e.key === "Enter") e.preventDefault();
                }}
            >
                <div className="cxid-head">
                    <span className="cxid-title" id="sv-reset-title">
                        Reset to defaults
                    </span>
                    <button type="button" className="cxid-exit" aria-label="Close" data-testid="sv-reset-close" onClick={onClose}>
                        &times;
                    </button>
                </div>
                <div className="cxid-body">
                    <p className="settings-reset__message" data-testid="sv-reset-message">
                        {message}
                    </p>
                    <div className="cxid-confirm-row">
                        <button type="button" className="cxid-confirm" data-testid="sv-reset-confirm-btn" onClick={onConfirm}>
                            Confirm Reset
                        </button>
                    </div>
                </div>
            </div>
        </div>,
        document.body,
    );
}
