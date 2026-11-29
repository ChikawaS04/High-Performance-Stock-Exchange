/**
 * The folder model shared by both settings views (P21-4): the price chart's settings
 * view and the main Settings view render a tree of these through SettingsViewShell.
 * Pure, no React.
 *
 * A folder with children is a parent: the content pane lists its subfolders as entries.
 * A folder without children is a leaf and holds rows. Paths are slash-separated from
 * the root, whose path is "".
 */

export interface ViewFolder {
    /** Slash-separated path from the root, "" for the root ("display/candles"). */
    readonly path: string;
    readonly label: string;
    readonly children: readonly ViewFolder[];
    /** None of the folder's rows applies in the current state (the chart view only). */
    readonly dim: boolean;
    /** Why it is dim, shown on its listing entry; null when live. */
    readonly note: string | null;
}

export const ROOT_PATH = "";

/** The folder at a path, or null when it is not in the tree (hidden or unknown). */
export function findFolder<F extends ViewFolder>(root: F, path: string): F | null {
    if (path === root.path) return root;
    for (const c of root.children as readonly F[]) {
        if (path === c.path || path.startsWith(`${c.path}/`)) return findFolder(c, path);
    }
    return null;
}

/** The folder at a path, or its nearest ancestor in the tree (the root at worst). */
export function resolveFolder<F extends ViewFolder>(root: F, path: string): F {
    let p = path;
    for (;;) {
        const f = findFolder(root, p);
        if (f !== null) return f;
        if (p === ROOT_PATH) return root;
        const cut = p.lastIndexOf("/");
        p = cut < 0 ? ROOT_PATH : p.slice(0, cut);
    }
}

/** The breadcrumb trail from the root to a folder in the tree, inclusive. */
export function crumbs<F extends ViewFolder>(root: F, path: string): readonly F[] {
    const target = resolveFolder(root, path);
    const out: F[] = [root];
    let at = root;
    while (at.path !== target.path) {
        const next = (at.children as readonly F[]).find((c) => target.path === c.path || target.path.startsWith(`${c.path}/`));
        if (next === undefined) break;
        out.push(next);
        at = next;
    }
    return out;
}

/** Every folder below the root, depth first, in tree order (the tree pane's buttons). */
export function flatten<F extends ViewFolder>(root: F): readonly { readonly folder: F; readonly depth: number }[] {
    const out: { folder: F; depth: number }[] = [];
    const walk = (f: F, depth: number): void => {
        for (const c of f.children as readonly F[]) {
            out.push({ folder: c, depth });
            walk(c, depth + 1);
        }
    };
    walk(root, 0);
    return out;
}
