(function (slug, chapter, lang, decoyPaths, step) {
    const SKIP = new Set(['return', 'child', 'sibling', 'alternate', '_owner', 'stateNode', 'ref', 'images', 'veil']);
    const MAX_DEPTH = 5;
    const ZOOM = '0.05';
    const HOOK_KEY = Symbol.for('__lunarReaderHook');
    const COLLECTED_KEY = Symbol.for('__lunarReaderCollected');
    const TOTAL_KEY = Symbol.for('__lunarReaderTotal');

    function fields(value) {
        const out = {};
        for (const name of Object.getOwnPropertyNames(value)) {
            if (name === '__reactFiber$0' || name === 'veil') continue;
            const descriptor = Object.getOwnPropertyDescriptor(value, name);
            if (descriptor && 'value' in descriptor) out[name] = descriptor.value;
        }
        return out;
    }

    function isThisChapter(value, withSlug) {
        const values = Object.values(value).map(String);
        return values.includes(chapter) && values.includes(lang) && (!withSlug || values.includes(slug));
    }

    function isDecoy(url) {
        try {
            const path = new URL(url, document.baseURI).pathname;
            return decoyPaths.some((prefix) => path.startsWith(prefix));
        } catch {
            return false;
        }
    }

    function parsePct(value, fallback) {
        if (typeof value !== 'string' || !value) return fallback;
        const match = value.match(/([\d.]+)%/);
        if (!match) return fallback;
        const parsed = Number.parseFloat(match[1]);
        return Number.isFinite(parsed) ? parsed / 100 : fallback;
    }

    function isPointsLock(value) {
        return typeof value.price === 'number' && 'balance' in value && isThisChapter(value, false);
    }

    function isDenial(value) {
        return typeof value.reason === 'string' && typeof value.message === 'string';
    }

    function findFiberState(root) {
        const found = {};
        const seen = new Map();

        function scan(value, depth) {
            if (!value || typeof value !== 'object' || depth > MAX_DEPTH || seen.get(value) <= depth) return;
            seen.set(value, depth);
            let own;
            // Other frames' windows throw on access
            try {
                if (value instanceof Node) return;
                own = fields(value);
                if (own.$$typeof) return;
            } catch {
                return;
            }
            if (!Array.isArray(value)) {
                if (!found.lock && isPointsLock(own)) found.lock = own;
                if (!found.denial && isDenial(own)) found.denial = own;
            }
            for (const [key, child] of Object.entries(own)) {
                if (!SKIP.has(key)) scan(child, depth + 1);
            }
        }

        const fibers = [root];
        while (fibers.length && !found.lock && !found.denial) {
            const fiber = fields(fibers.pop());
            scan(fiber.memoizedProps, 0);
            for (let hook = fiber.memoizedState; hook && typeof hook === 'object';) {
                const own = fields(hook);
                if (!('next' in own)) break;
                scan(own.memoizedState, 0);
                hook = own.next;
            }
            if (fiber.sibling) fibers.push(fiber.sibling);
            if (fiber.child) fibers.push(fiber.child);
        }
        return found;
    }

    const wrappers = [...document.querySelectorAll('[data-page-index]')];
    if (wrappers.length > 0) {
        const hook = window[HOOK_KEY];
        const collected = window[COLLECTED_KEY] || (window[COLLECTED_KEY] = new Map());
        let total = Math.max(window[TOTAL_KEY] || 0, wrappers.length);
        let mounted = 0;
        let sawDecoy = false;
        let pendingVeil = Boolean(hook?.hasPending?.());

        document.documentElement.style.zoom = ZOOM;
        hook?.flushObservers?.();

        for (const wrapper of wrappers) {
            const idx = Number.parseInt(wrapper.getAttribute('data-page-index') || '', 10);
            if (!Number.isInteger(idx) || idx < 0) continue;
            if (idx + 1 > total) total = idx + 1;

            const img = wrapper.querySelector('img[draggable="false"]') || wrapper.querySelector('img');
            const rawSrc = img?.getAttribute('src') || '';
            if (!rawSrc || rawSrc.startsWith('data:') || rawSrc.startsWith('blob:')) continue;
            mounted++;

            let absUrl;
            try {
                absUrl = new URL(rawSrc, document.baseURI).href;
            } catch {
                continue;
            }
            if (isDecoy(absUrl)) {
                sawDecoy = true;
                continue;
            }
            if (!img.complete || img.naturalWidth <= 32) continue;

            const canvases = [...wrapper.querySelectorAll('canvas')];
            if (canvases.length > 0) {
                if (!hook || canvases.some((c) => !hook.isReady(c))) {
                    pendingVeil = true;
                    continue;
                }
                const tiles = canvases.map((c) => {
                    const data = hook.capture(c);
                    if (!data) return null;
                    return {
                        left: parsePct(c.style.left, 0),
                        top: parsePct(c.style.top, 0),
                        width: parsePct(c.style.width, 1),
                        height: parsePct(c.style.height, 1),
                        data,
                    };
                });
                if (tiles.some((t) => !t)) {
                    pendingVeil = true;
                    continue;
                }
                collected.set(idx, { url: absUrl, tiles });
            } else if (!collected.has(idx)) {
                collected.set(idx, { url: absUrl, tiles: [] });
            }
        }
        window[TOTAL_KEY] = total;

        const page = document.documentElement;
        const vh = window.innerHeight || page.clientHeight || 800;
        const bottom = step * vh >= page.scrollHeight;
        const firstUncollected = bottom ? wrappers.find((wrapper) => {
            const idx = Number.parseInt(wrapper.getAttribute('data-page-index') || '', 10);
            return Number.isInteger(idx) && idx >= 0 && !collected.has(idx);
        }) : null;
        if (firstUncollected) {
            firstUncollected.scrollIntoView?.({ block: 'center', behavior: 'instant' });
        } else {
            window.scrollTo({ top: step * vh, behavior: 'instant' });
        }
        hook?.flushObservers?.();

        const pages = [];
        let veilCount = 0;
        if (total > 0 && collected.size === total) {
            for (let i = 0; i < total; i++) {
                const entry = collected.get(i);
                if (!entry) break;
                pages.push(entry);
                veilCount += entry.tiles.length;
            }
        }
        const first = wrappers[0];
        const firstImg = first?.querySelector('img[draggable="false"]') || first?.querySelector('img');
        const firstSrc = firstImg?.getAttribute('src') || '';
        const firstTag = first?.querySelector('canvas')
            ? 'C'
            : firstImg
                ? 'I' + (!firstSrc ? 'e' : firstSrc.startsWith('blob:') ? 'b' : firstSrc.startsWith('data:') ? 'd' : 'u')
                : (first?.textContent || '').includes('Loading')
                    ? 'L'
                    : (first?.firstElementChild ? 'E' : '0');
        const firstBox = first?.getBoundingClientRect?.();
        const boxStr = firstBox ? `${Math.round(firstBox.width)}x${Math.round(firstBox.height)}` : '';
        const ioStr = hook?.ioInfo?.() || 'x';
        const diag = `${firstTag} h${hook ? 1 : 0} o${ioStr} ${boxStr}`.trim();

        return {
            pages: pages.length === total ? pages : null,
            total,
            mounted,
            collected: collected.size,
            veilCount,
            pendingVeil,
            bottom,
            decoy: sawDecoy,
            path: typeof location !== 'undefined' ? location.pathname : null,
            diag,
        };
    }

    const body = fields(document.body);
    const key = Object.keys(body).find((name) => name.startsWith('__reactFiber$'));
    if (key) {
        let root = body[key];
        for (let parent = fields(root).return; parent; parent = fields(parent).return) root = parent;
        const found = findFiberState(root);
        if (found.lock) return { price: found.lock.price, balance: found.lock.balance };
        if (found.denial) return { reason: found.denial.reason, message: found.denial.message };
    }

    const unavailableHeading = document.querySelector('main h3')?.textContent?.trim();
    if (unavailableHeading === 'Language Not Available' || unavailableHeading === 'Chapter Not Available') {
        const detail = document.querySelector('main p')?.textContent?.trim();
        return { reason: 'unavailable', message: detail || unavailableHeading };
    }

    const visible = (selector) =>
        [...document.querySelectorAll(selector)].some((widget) => (widget.parentElement || widget).getBoundingClientRect().height > 0);
    const puzzle = 'iframe[src*="hcaptcha"][src*="frame=challenge"]';
    const puzzleOpen = [...document.querySelectorAll(puzzle)].some((frame) => frame.getBoundingClientRect().height > 0);
    const turnstile = visible('input[name="cf-turnstile-response"]');
    return {
        check: turnstile || puzzleOpen || visible('textarea[name="h-captcha-response"], iframe[src*="hcaptcha"]'),
        turnstile,
        area: puzzleOpen ? puzzle : null,
        path: typeof location !== 'undefined' ? location.pathname : null,
    };
})
