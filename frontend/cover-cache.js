const coverCache = (() => {
    const DATABASE = 'musiccloud-cover-cache';
    const FILES = 'files';
    const METADATA = 'metadata';
    const BATCH = 'batch';
    const DOWNLOAD_CONCURRENCY = 4;
    const DOWNLOAD_TIMEOUT_MS = 20_000;
    const SIZE_PROBE_TIMEOUT_MS = 2_500;
    const SIZE_PROBES_PER_FORMAT = 8;
    const MAX_SIZE_PROBES = 24;
    let database;

    function openDatabase() {
        if (!database) database = new Promise((resolve, reject) => {
            const request = indexedDB.open(DATABASE, 1);
            request.onupgradeneeded = () => {
                request.result.createObjectStore(FILES);
                request.result.createObjectStore(METADATA, { keyPath: 'key' });
            };
            request.onerror = () => reject(request.error);
            request.onsuccess = () => {
                const db = request.result;
                db.onversionchange = () => { db.close(); database = null; };
                resolve(db);
            };
        });
        return database;
    }

    async function transaction(stores, mode, work) {
        const db = await openDatabase();
        return new Promise((resolve, reject) => {
            const tx = db.transaction(stores, mode);
            let result;
            tx.oncomplete = () => resolve(result);
            tx.onabort = () => reject(tx.error);
            try {
                work(tx, value => { result = value; });
            } catch (error) {
                tx.abort();
                reject(error);
            }
        });
    }

    function cacheKey(path) {
        if (!path) return null;
        try {
            const url = new URL(path, location.href);
            if (url.origin === location.origin && /^\/(covers|custom-covers)\/[^/]/.test(url.pathname)) {
                return url.pathname + url.search;
            }
        } catch (_) {}
        return null;
    }

    function readCover(key) {
        return transaction(FILES, 'readonly', (tx, result) => {
            const request = tx.objectStore(FILES).get(key);
            request.onsuccess = () => result(request.result);
        });
    }

    function readState() {
        return transaction(METADATA, 'readonly', (tx, result) => {
            const request = tx.objectStore(METADATA).getAll();
            request.onsuccess = () => {
                const entries = new Map();
                let batch;
                for (const record of request.result) {
                    if (record.key === BATCH) batch = record;
                    else entries.set(record.key, record);
                }
                result({ batch, entries });
            };
        });
    }

    const newId = () => Array.from(crypto.getRandomValues(new Uint32Array(4))).join('-');

    // A stopped or replaced download cannot write files back after a clear or restart in another tab.
    function writeBatch(expectedId, write) {
        return transaction([FILES, METADATA], 'readwrite', (tx, result) => {
            const metadata = tx.objectStore(METADATA);
            const request = metadata.get(BATCH);
            request.onsuccess = () => {
                const matches = request.result?.id === expectedId;
                if (matches) write(metadata, tx.objectStore(FILES));
                result(matches);
            };
        });
    }

    async function fetchCover(key, signal) {
        const controller = new AbortController();
        const timeout = setTimeout(() => controller.abort(), DOWNLOAD_TIMEOUT_MS);
        const stop = () => controller.abort();
        signal.addEventListener('abort', stop, { once: true });
        if (signal.aborted) stop();
        try {
            const response = await fetch(key, { cache: 'no-store', mode: 'same-origin', signal: controller.signal });
            if (!response.ok || !/^image\//i.test(response.headers.get('Content-Type') || '')) {
                response.body?.cancel().catch(() => {});
                if (!response.redirected && (response.status === 404 || response.status === 410)) return null;
                throw new Error('Cover unavailable');
            }
            const blob = await response.blob();
            const source = URL.createObjectURL(blob);
            try {
                const image = new Image();
                image.src = source;
                await image.decode();
            } finally {
                URL.revokeObjectURL(source);
            }
            return blob;
        } finally {
            clearTimeout(timeout);
            signal.removeEventListener('abort', stop);
        }
    }

    async function probeCoverSize(key, signal) {
        try {
            const response = await fetch(key, { method: 'HEAD', cache: 'no-store', signal });
            return response.ok ? Number(response.headers.get('Content-Length')) || 0 : 0;
        } catch (_) {
            return 0;
        }
    }

    async function probeUnknownSizes(sizes, groups) {
        // Sample file types separately because embedded JPEG and PNG sizes often differ substantially.
        const samples = [...groups.values()].map(keys => {
            const unknown = keys.filter(key => !sizes.get(key));
            const count = Math.min(SIZE_PROBES_PER_FORMAT, unknown.length);
            return Array.from({ length: count }, (_, index) => unknown[Math.floor((index + 0.5) * unknown.length / count)]);
        });
        const queue = [];
        for (let index = 0; index < SIZE_PROBES_PER_FORMAT && queue.length < MAX_SIZE_PROBES; index++) {
            for (const sample of samples) {
                if (sample[index]) queue.push(sample[index]);
                if (queue.length === MAX_SIZE_PROBES) break;
            }
        }
        if (!queue.length) return;
        const controller = new AbortController();
        const timeout = setTimeout(() => controller.abort(), SIZE_PROBE_TIMEOUT_MS);
        let index = 0;
        async function worker() {
            while (index < queue.length && !controller.signal.aborted) {
                const key = queue[index++];
                sizes.set(key, await probeCoverSize(key, controller.signal));
            }
        }
        try {
            await Promise.all(Array.from({ length: Math.min(DOWNLOAD_CONCURRENCY, queue.length) }, () => worker()));
        } finally {
            clearTimeout(timeout);
        }
    }

    async function planCovers(songs, entries, batch) {
        const sizes = new Map();
        const downloadId = batch?.downloadId ?? batch?.id;
        for (const song of songs) {
            const key = cacheKey(song.CoverPath);
            if (!key || sizes.has(key)) continue;
            const entry = entries.get(key);
            if (downloadId && entry?.missingBy === downloadId && !song.CoverSize) continue;
            sizes.set(key, song.CoverSize || entry?.size || 0);
        }
        const groups = new Map();
        for (const key of sizes.keys()) {
            const extension = (key.match(/\.(\w+)(?:\?|$)/)?.[1] || '').toLowerCase();
            const format = extension === 'jpeg' ? 'jpg' : extension;
            if (!groups.has(format)) groups.set(format, []);
            groups.get(format).push(key);
        }
        if (songs.length && !('CoverSize' in songs[0])) {
            // Older backends omit cover sizes. Sample a few headers without downloading image data.
            await probeUnknownSizes(sizes, groups);
        }
        const known = [...sizes.values()].filter(size => size > 0);
        let estimate = null;
        if (known.length) {
            const average = known.reduce((total, size) => total + size, 0) / known.length;
            estimate = 0;
            for (const keys of groups.values()) {
                const measured = keys.map(key => sizes.get(key)).filter(size => size > 0);
                const groupAverage = measured.length ? measured.reduce((total, size) => total + size, 0) / measured.length : average;
                estimate += keys.length * groupAverage;
            }
            estimate = Math.round(estimate);
        }
        return { songs, urls: [...sizes.keys()], estimate };
    }

    const requests = new WeakMap();
    const lazyImages = typeof IntersectionObserver === 'function' && new IntersectionObserver(entries => {
        for (const { isIntersecting, target } of entries) {
            if (!isIntersecting) continue;
            lazyImages.unobserve(target);
            const request = requests.get(target);
            if (request) loadImage(target, request);
        }
    }, { rootMargin: '240px' });

    function releaseImage(img) {
        lazyImages && lazyImages.unobserve(img);
        const request = requests.get(img);
        if (request?.objectUrl) URL.revokeObjectURL(request.objectUrl);
        requests.delete(img);
    }

    function showFallback(img, request) {
        img.onerror = null;
        const { fallback, onSource } = request.options;
        if (fallback) {
            img.classList.add('fallback-cover');
            img.src = fallback;
        } else {
            img.hidden = true;
            img.removeAttribute('src');
        }
        request.source = '';
        onSource?.('');
    }

    async function loadImage(img, request) {
        const { key, path, options } = request;
        const blob = key && await readCover(key).catch(() => null);
        if (requests.get(img) !== request) return;

        request.objectUrl = blob ? URL.createObjectURL(blob) : null;
        img.onerror = () => {
            if (requests.get(img) !== request) return;
            if (request.objectUrl) {
                URL.revokeObjectURL(request.objectUrl);
                request.objectUrl = null;
                img.src = request.source = path;
                options.onSource?.(path);
            } else {
                showFallback(img, request);
            }
        };
        img.src = request.source = request.objectUrl || path;
        options.onSource?.(request.source);
    }

    function setImage(img, path, options = {}, refresh = false) {
        if (!img) return;
        path = path || '';
        const previous = requests.get(img);
        if (!refresh && previous?.path === path) {
            options.onSource?.(previous.source || '');
            return;
        }

        releaseImage(img);
        const request = { path, key: cacheKey(path), options };
        requests.set(img, request);
        img.toggleAttribute('data-cover-cache', Boolean(request.key));
        img.onerror = null;
        img.removeAttribute('src');
        img.classList.remove('fallback-cover');
        img.hidden = false;
        if (!path) showFallback(img, request);
        else if (request.key && img.loading === 'lazy' && lazyImages) lazyImages.observe(img);
        else loadImage(img, request);
    }

    function observeList(list) {
        new MutationObserver(records => {
            for (const { removedNodes } of records) {
                for (const node of removedNodes) {
                    node.querySelectorAll?.('img[data-cover-cache]').forEach(img => {
                        if (!img.isConnected) releaseImage(img);
                    });
                }
            }
        }).observe(list, { childList: true, subtree: true });
    }

    function refreshImages(entries, changed) {
        for (const img of document.querySelectorAll('img[data-cover-cache]')) {
            const request = requests.get(img);
            if (request?.source === undefined) continue;
            const cached = Boolean(entries.get(request.key)?.size);
            if (Boolean(request.objectUrl) !== cached || changed?.has(request.key)) {
                setImage(img, request.path, request.options, true);
            }
        }
    }

    function formatSize(bytes) {
        const units = ['B', 'KB', 'MB', 'GB'];
        let unit = 0;
        while (bytes >= 1024 && unit < units.length - 1) {
            bytes /= 1024;
            unit++;
        }
        return `${Number(bytes.toFixed(1))} ${units[unit]}`;
    }

    function batchProgress(batch, entries) {
        const pending = [];
        const failed = [];
        let saved = 0;
        const downloadId = batch?.downloadId ?? batch?.id;
        for (const key of batch?.urls || []) {
            const entry = entries.get(key);
            if (entry?.missingBy === downloadId) continue;
            if (entry?.size && (!batch.force || entry.savedBy === downloadId)) saved++;
            else if (batch.finished || entry?.failedBy === downloadId) failed.push(key);
            else pending.push(key);
        }
        return { saved, pending, failed };
    }

    let renderSettings = () => {};

    function bindSettings(translate, fetchCatalog, applyCatalog) {
        const title = document.getElementById('cover-cache-title');
        const start = document.getElementById('cover-cache-download');
        const renew = document.getElementById('cover-cache-refresh');
        const pause = document.getElementById('cover-cache-pause');
        const retry = document.getElementById('cover-cache-retry');
        const remove = document.getElementById('cover-cache-delete');
        const status = document.getElementById('cover-cache-status');
        const progress = document.getElementById('cover-cache-progress');
        const counts = document.getElementById('cover-cache-counts');
        const estimateLabel = document.getElementById('cover-cache-estimate');
        const changes = typeof BroadcastChannel === 'function' ? new BroadcastChannel(DATABASE) : null;
        let storageReady = false;
        let operation = '';
        let notice = 'coverCacheChecking';
        let activeDownload;
        let previewEstimate;
        let catalogRevision = 0;
        let stats;

        function batchEstimate() {
            const { total = 0, planned = 0, plannedBytes = null } = stats || {};
            return {
                count: total,
                bytes: planned && plannedBytes !== null ? Math.round(plannedBytes * total / planned) : null,
            };
        }

        function setStats(batch, entries) {
            const { saved, failed, pending } = batchProgress(batch, entries);
            const bytes = [...entries.values()].reduce((total, entry) => total + (entry.size || 0), 0);
            if (!batch && stats?.hasBatch) previewEstimate ??= batchEstimate();
            stats = {
                total: saved + pending.length + failed.length, saved, bytes, pending: pending.length, failed: failed.length,
                hasBatch: Boolean(batch), paused: batch?.paused,
                planned: batch?.urls.length || 0, plannedBytes: batch?.estimate ?? null,
            };
            return pending;
        }

        renderSettings = () => {
            const { total = 0, saved = 0, failed = 0, pending = 0, bytes = 0, hasBatch = false, paused = false } = stats || {};
            const busy = Boolean(operation);
            title.textContent = translate('coverCacheTitle');
            start.textContent = translate('coverCacheDownload');
            start.hidden = Boolean(activeDownload) || (!busy && pending > 0);
            start.disabled = !storageReady || busy;
            renew.textContent = translate('coverCacheRefresh');
            renew.hidden = !hasBatch || Boolean(activeDownload);
            renew.disabled = !storageReady || busy;
            pause.textContent = translate('coverCachePause');
            pause.hidden = !activeDownload;
            pause.disabled = Boolean(activeDownload?.signal.aborted);
            retry.textContent = translate(pending ? 'coverCacheResume' : 'coverCacheRetry');
            retry.hidden = busy || (!pending && !failed);
            retry.classList.toggle('btn-primary', pending > 0);
            retry.classList.toggle('btn-secondary', !pending);
            remove.textContent = translate('coverCacheDelete');
            remove.hidden = Boolean(activeDownload) || (!total && bytes === 0);
            remove.disabled = !storageReady || busy;

            let statusKey = notice;
            if (!statusKey) {
                if (pending) statusKey = paused ? 'coverCachePaused' : 'coverCacheInterrupted';
                else if (failed) statusKey = 'coverCacheFailed';
                else if (total) statusKey = 'coverCacheDone';
                else statusKey = hasBatch ? 'coverCacheNoCovers' : 'coverCacheEmpty';
            }
            const message = translate(statusKey, { count: pending || failed });
            if (status.textContent !== message) status.textContent = message;
            counts.textContent = translate('coverCacheCounts', { saved, total, size: formatSize(bytes) });
            counts.hidden = !hasBatch;
            const estimate = previewEstimate ?? batchEstimate();
            estimateLabel.hidden = !estimate.count;
            if (estimate.count) {
                estimateLabel.textContent = translate(estimate.bytes === null ? 'coverCacheEstimateUnknown' : 'coverCacheEstimate', {
                    count: estimate.count,
                    size: estimate.bytes === null ? '' : formatSize(estimate.bytes),
                });
            }
            progress.hidden = !total && operation !== 'download';
            progress.setAttribute('aria-label', translate('coverCacheProgress'));
            if (notice === 'coverCachePreparing') progress.removeAttribute('value');
            else {
                progress.max = total || 1;
                progress.value = saved + failed;
            }
        };

        async function refreshState(changed) {
            try {
                const { batch, entries } = await readState();
                if (operation) return;
                storageReady = true;
                setStats(batch, entries);
                refreshImages(entries, changed);
            } catch (_) {
                if (operation) return;
                storageReady = false;
            }
            if (!storageReady) notice = 'coverCacheUnavailable';
            else if (['coverCacheChecking', 'coverCacheUnavailable'].includes(notice)) notice = '';
            renderSettings();
        }

        async function getPlan(entries, batch) {
            const catalog = await fetchCatalog();
            return planCovers(catalog, entries, batch);
        }

        async function download(action) {
            if (operation || !storageReady) return;
            const newBatch = action === 'start' || action === 'refresh';
            catalogRevision++;
            operation = 'download';
            notice = 'coverCachePreparing';
            const changed = new Set();
            renderSettings();
            try {
                const { batch: previous, entries } = await readState();
                if (!newBatch && !previous) return;
                let plan;
                if (newBatch) {
                    try {
                        plan = await getPlan(entries);
                    } catch (_) {
                        notice = 'coverCacheLibraryFailed';
                        return;
                    }
                }
                const run = newId();
                const batch = newBatch
                    ? { key: BATCH, downloadId: run, urls: plan.urls, estimate: plan.estimate, force: action === 'refresh' }
                    : { ...previous, downloadId: previous.downloadId ?? previous.id };
                Object.assign(batch, { id: run, paused: false, finished: false });

                const failuresToRetry = action === 'retry' ? batchProgress(previous, entries).failed : [];
                if (!await writeBatch(previous?.id, metadata => {
                    metadata.put(batch);
                    for (const key of failuresToRetry) {
                        const record = entries.get(key);
                        if (record?.failedBy !== batch.downloadId) continue;
                        const { failedBy, ...retained } = record;
                        entries.set(key, retained);
                        metadata.put(retained);
                    }
                })) return;

                previewEstimate = undefined;
                if (plan) applyCatalog(plan.songs);
                const pending = setStats(batch, entries);
                activeDownload = new AbortController();
                const signal = activeDownload.signal;
                notice = 'coverCacheDownloading';
                renderSettings();

                let index = 0;
                let current = true;
                async function worker() {
                    while (current && !signal.aborted && index < pending.length) {
                        const key = pending[index++];
                        const previousEntry = entries.get(key);
                        try {
                            const blob = await fetchCover(key, signal);
                            if (!current || signal.aborted) return;
                            const entry = blob
                                ? { key, size: blob.size, savedBy: batch.downloadId }
                                : { ...previousEntry, key, missingBy: batch.downloadId };
                            const written = await writeBatch(batch.id, (metadata, files) => {
                                metadata.put(entry);
                                if (blob) files.put(blob, key);
                            });
                            if (!written) {
                                current = false;
                                return;
                            }
                            entries.set(key, entry);
                            if (blob) {
                                changed.add(key);
                                stats.saved++;
                                stats.bytes += blob.size - (previousEntry?.size || 0);
                            } else {
                                stats.total--;
                            }
                        } catch (_) {
                            if (!current || signal.aborted) return;
                            const entry = { ...previousEntry, key, failedBy: batch.downloadId };
                            if (!await writeBatch(batch.id, metadata => metadata.put(entry))) {
                                current = false;
                                return;
                            }
                            entries.set(key, entry);
                            stats.failed++;
                        }
                        stats.pending--;
                        renderSettings();
                    }
                }
                const outcomes = await Promise.allSettled(
                    Array.from({ length: Math.min(DOWNLOAD_CONCURRENCY, pending.length) }, () => worker()),
                );
                if (outcomes.some(result => result.status === 'rejected')) throw new Error('Could not update cover cache');
                if (current) {
                    await writeBatch(batch.id, (metadata, files) => {
                        metadata.put({ ...batch, paused: signal.aborted, finished: !signal.aborted });
                        if (signal.aborted || stats.failed) return;
                        const wanted = new Set(batch.urls);
                        for (const key of entries.keys()) {
                            if (wanted.has(key)) continue;
                            metadata.delete(key);
                            files.delete(key);
                        }
                    });
                }
            } catch (_) {
                notice = 'coverCacheOperationFailed';
            } finally {
                if (notice !== 'coverCacheLibraryFailed' && notice !== 'coverCacheOperationFailed') notice = '';
                activeDownload = null;
                operation = '';
                await refreshState(changed);
                changes?.postMessage({ changed: [...changed] });
            }
        }

        async function clear() {
            if (operation || !storageReady) return;
            operation = 'delete';
            notice = 'coverCacheDeleting';
            renderSettings();
            try {
                await transaction([FILES, METADATA], 'readwrite', tx => {
                    tx.objectStore(FILES).clear();
                    tx.objectStore(METADATA).clear();
                });
                notice = 'coverCacheDeleted';
                changes?.postMessage({ changed: [] });
            } catch (_) {
                notice = 'coverCacheOperationFailed';
            } finally {
                operation = '';
                await refreshState();
            }
        }

        start.addEventListener('click', () => download('start'));
        renew.addEventListener('click', () => download('refresh'));
        pause.addEventListener('click', () => {
            if (!activeDownload || activeDownload.signal.aborted) return;
            notice = 'coverCachePausing';
            activeDownload.abort();
            renderSettings();
        });
        retry.addEventListener('click', () => download(stats?.pending ? 'resume' : 'retry'));
        remove.addEventListener('click', clear);
        changes?.addEventListener('message', event => {
            if (!operation) {
                catalogRevision++;
                previewEstimate = undefined;
                notice = '';
                refreshState(new Set(event.data?.changed || []));
            }
        });
        window.addEventListener('focus', () => refreshState());
        if (typeof IntersectionObserver === 'function') {
            const nearby = new IntersectionObserver(async entries => {
                if (!entries.some(entry => entry.isIntersecting) || operation) return;
                nearby.disconnect();
                const revision = catalogRevision;
                try {
                    const state = await readState();
                    const plan = await getPlan(state.entries, state.batch);
                    if (revision === catalogRevision && !operation) {
                        previewEstimate = { count: plan.urls.length, bytes: plan.estimate };
                        renderSettings();
                    }
                } catch (_) {
                    // The download button can fetch a fresh estimate after a failed preview.
                }
            });
            nearby.observe(document.getElementById('mc-settings') || document.getElementById('profile-modal'));
        }
        renderSettings();
        refreshState();
    }

    return { bindSettings, setImage, observeList, translateSettings: () => renderSettings() };
})();
