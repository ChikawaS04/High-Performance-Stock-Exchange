/**
 * The settings view rows (P21-4): one set of row components, rendered by both the
 * price chart's settings view and the main Settings view, so the two can never drift.
 * Each renders the §11 markup exactly as the chart view always has: a
 * `settings-pop__row` (disabled: `--disabled`), the name on the left (with an optional
 * inline note) and the control on the right.
 *
 * Whether a row is disabled is an input. The chart view passes its chart-type rule
 * (registry.isAvailable); the main view passes false, since every row there is always
 * enabled (D10). Per-option disabling (footprint's 5s and 15s) is a value constraint
 * and is passed by both.
 */

import type { ReactNode } from "react";

import { FieldMenu } from "./FieldMenu";
import { settingsRowClass } from "./IndicatorRows";

export interface RowOption<T> {
    readonly value: T;
    readonly label: string;
    readonly testId: string;
    /** This option alone is refused (the row stays live). */
    readonly disabled?: boolean;
}

interface RowBase {
    readonly rowTestId: string;
    readonly label: string;
    /** An inline dim note after the name (`settings-pop__note`). */
    readonly note?: ReactNode;
    readonly ariaLabel: string;
    readonly disabled: boolean;
}

/** The §11.3 two-option switch. `sans` (the default) for word labels, off for units. */
export function ToggleRow<T>({
    rowTestId,
    label,
    note,
    ariaLabel,
    disabled,
    options,
    value,
    onChange,
    sans = true,
}: RowBase & {
    readonly options: readonly RowOption<T>[];
    readonly value: T;
    readonly onChange: (next: T) => void;
    readonly sans?: boolean;
}) {
    return (
        <div className={settingsRowClass(disabled)} data-testid={rowTestId}>
            <span className="settings-pop__name">
                {label}
                {note ?? null}
            </span>
            <span className="settings-toggle" role="group" aria-label={ariaLabel}>
                {options.map((o) => (
                    <button
                        key={String(o.value)}
                        type="button"
                        className={sans ? "settings-toggle__opt settings-toggle__opt--sans" : "settings-toggle__opt"}
                        aria-pressed={value === o.value}
                        disabled={disabled}
                        data-testid={o.testId}
                        onClick={() => onChange(o.value)}
                    >
                        {o.label}
                    </button>
                ))}
            </span>
        </div>
    );
}

/** The §11.2 radio set. */
export function RadioRow<T>({
    rowTestId,
    label,
    note,
    ariaLabel,
    disabled,
    name,
    options,
    value,
    onChange,
}: RowBase & {
    readonly name: string;
    readonly options: readonly RowOption<T>[];
    readonly value: T;
    readonly onChange: (next: T) => void;
}) {
    return (
        <div className={settingsRowClass(disabled)} data-testid={rowTestId}>
            <span className="settings-pop__name">
                {label}
                {note ?? null}
            </span>
            <span className="settings-radio" role="radiogroup" aria-label={ariaLabel}>
                {options.map((o) => {
                    const off = disabled || o.disabled === true;
                    return (
                        <label key={String(o.value)} className={off ? "settings-radio__opt settings-radio__opt--disabled" : "settings-radio__opt"}>
                            <input
                                type="radio"
                                name={name}
                                checked={value === o.value}
                                disabled={off}
                                onChange={() => onChange(o.value)}
                                data-testid={o.testId}
                            />
                            {o.label}
                        </label>
                    );
                })}
            </span>
        </div>
    );
}

/** The §11.5 single-select (FieldMenu's white trigger). */
export function SelectRow({
    rowTestId,
    label,
    note,
    ariaLabel,
    disabled,
    menuTestId,
    options,
    value,
    onChange,
}: RowBase & {
    readonly menuTestId: string;
    readonly options: readonly { readonly value: string; readonly label: string }[];
    readonly value: string;
    readonly onChange: (next: string) => void;
}) {
    return (
        <div className={settingsRowClass(disabled)} data-testid={rowTestId}>
            <span className="settings-pop__name">
                {label}
                {note ?? null}
            </span>
            <FieldMenu
                testId={menuTestId}
                ariaLabel={ariaLabel}
                options={options}
                value={value}
                triggerLabel={options.find((o) => o.value === value)?.label ?? value}
                onSelect={onChange}
            />
        </div>
    );
}
