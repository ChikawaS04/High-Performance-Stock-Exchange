/**
 * React state backed by a persisted setting (UI polish D10, DESIGN_SYSTEM.md §13).
 *
 * Reads the stored value once on mount (validated, falling back to the default),
 * and writes on every change, in the setter rather than on unmount, so closing the
 * app at any moment keeps the last value. Live instances of the same key (the price
 * chart page and its floating overlay, for example) stay in step through a module
 * listener set, so a change in one is reflected in the other at once.
 *
 * Reset (P21-4, the main Settings view's Reset to defaults and the Windows actions):
 * resetSetting removes the stored key, so it reads as "never chosen", hands every live
 * instance the default, and tells reset listeners (onSettingReset) about it. A
 * floating window listens there to snap to its default size and position, since it
 * keeps its live rect in local state.
 */

import { useCallback, useEffect, useState } from "react";

import { readSetting, removeSetting, writeSetting } from "./persist";
import type { Validator } from "./persist";

type Listener = (value: unknown) => void;

const listeners = new Map<string, Set<Listener>>();
const resetListeners = new Map<string, Set<() => void>>();

/**
 * Remove a stored setting and put every live instance of the key back on `defaultValue`
 * (the key's registry default), then notify the key's reset listeners.
 */
export function resetSetting<T>(key: string, defaultValue: T): void {
    removeSetting(key);
    listeners.get(key)?.forEach((l) => l(defaultValue));
    resetListeners.get(key)?.forEach((l) => l());
}

/** Call `onReset` after each resetSetting of `key`. Returns the unsubscribe. */
export function onSettingReset(key: string, onReset: () => void): () => void {
    let set = resetListeners.get(key);
    if (set === undefined) {
        set = new Set();
        resetListeners.set(key, set);
    }
    set.add(onReset);
    return () => {
        set.delete(onReset);
        if (set.size === 0) resetListeners.delete(key);
    };
}

export function usePersistentSetting<T>(
    key: string,
    defaultValue: T,
    validate: Validator<T>,
): readonly [T, (next: T) => void] {
    const [value, setValue] = useState<T>(() => readSetting(key, defaultValue, validate));

    useEffect(() => {
        let set = listeners.get(key);
        if (set === undefined) {
            set = new Set();
            listeners.set(key, set);
        }
        const listener: Listener = (next) => setValue(next as T);
        set.add(listener);
        return () => {
            set.delete(listener);
            if (set.size === 0) listeners.delete(key);
        };
    }, [key]);

    const update = useCallback(
        (next: T): void => {
            writeSetting(key, next);
            setValue(next);
            listeners.get(key)?.forEach((l) => l(next));
        },
        [key],
    );

    return [value, update] as const;
}
