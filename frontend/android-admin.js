(() => {
    const path = "/api/admin/android-authorizations";
    const panelHash = "#android-activation";
    const modal = document.getElementById("android-modal");
    const entry = document.getElementById("android-panel-btn");
    const close = document.getElementById("android-close");
    const form = document.getElementById("android-generate");
    const generate = form.querySelector("button");
    const phone = document.getElementById("android-phone-name");
    const list = document.getElementById("android-authorizations");
    const status = document.getElementById("android-admin-status");
    const delivery = document.getElementById("android-delivery");
    const code = document.getElementById("android-code");
    let current = null;
    let configured = false;
    let busy = false;

    async function request(suffix = "", options = {}) {
        if (!requireValidTokenBeforeFetch()) throw new Error("请重新登录。");
        const response = await fetch(API_BASE + path + suffix, { ...options, headers: authHeaders() });
        throwIfUnauthorized(response);
        if (!response.ok) {
            if (response.status === 404 && !suffix) {
                throw new Error("安卓开通接口尚未加载。请重启 MusicCloud 后端，再点「刷新」。");
            }
            const error = await response.json().catch(() => ({}));
            throw new Error(typeof error.detail === "string" ? error.detail : "操作失败，请稍后重试。");
        }
        return response;
    }

    function clearDelivery() {
        current = null;
        code.value = "";
        delivery.hidden = true;
    }

    function showDelivery(item) {
        if (!modal.classList.contains("show")) return;
        current = item;
        document.getElementById("android-delivery-name").textContent = item.name;
        code.value = item.code;
        delivery.hidden = false;
    }

    function button(label, action) {
        const item = document.createElement("button");
        item.type = "button";
        item.className = "btn-secondary btn-sm";
        item.textContent = label;
        item.addEventListener("click", action);
        return item;
    }

    async function refresh() {
        const data = await (await request()).json();
        configured = data.configured;
        list.replaceChildren();
        if (!data.authorizations.length) {
            list.textContent = "暂无开通授权";
            list.classList.add("admin-note");
            return;
        }
        list.classList.remove("admin-note");
        const authorizations = data.authorizations.sort((first, second) =>
            Number(Boolean(first.revoked_at)) - Number(Boolean(second.revoked_at)));
        for (const item of authorizations) {
            const row = document.createElement("div");
            row.className = "android-authorization";
            const summary = document.createElement("div");
            const name = document.createElement("strong");
            name.textContent = item.name;
            const last = document.createElement("p");
            last.className = "admin-note";
            last.textContent = item.last_connected_at
                ? "最近连接 " + new Date(item.last_connected_at).toLocaleString() : "尚未连接";
            if (item.revoked_at) last.textContent += " · 已撤销";
            summary.append(name, last);
            row.append(summary);
            if (!item.revoked_at) {
                const actions = document.createElement("div");
                actions.className = "android-actions";
                actions.append(button("查看开通码和 APK", () => run(async () => {
                    showDelivery(await (await request("/" + item.id + "/resend", { method: "POST" })).json());
                    status.textContent = "已取回原来的 APK 和开通码。";
                })), button("撤销", () => {
                    if (busy || !window.confirm("撤销「" + item.name + "」？使用这套包的手机都会断开。")) return;
                    run(async () => {
                        await request("/" + item.id + "/revoke", { method: "POST" });
                        if (current?.id === item.id) clearDelivery();
                        await refresh();
                        status.textContent = "授权已撤销。";
                    });
                }));
                row.append(actions);
            }
            list.append(row);
        }
    }

    async function run(action, message = "") {
        if (busy) return;
        busy = true;
        generate.disabled = true;
        status.textContent = message;
        try {
            await action();
        } catch (error) {
            status.textContent = error.message;
        } finally {
            busy = false;
            generate.disabled = !configured;
        }
    }

    function load() {
        run(async () => {
            configured = false;
            await refresh();
            if (!configured) status.textContent = "安卓开通尚未配置，请查看管理员说明。";
        }, "正在读取开通授权…");
    }

    function openPanel(event) {
        event?.stopPropagation();
        if (!isCurrentUserAdmin() || modal.classList.contains("show")) return;
        closeModal(adminModal);
        closeModal(profileModal);
        closeModal(announcementModal);
        if (!openModal(modal)) return;
        close.focus();
        load();
    }

    function closePanel() {
        closeModal(modal);
        clearDelivery();
        if (window.location.hash === panelHash) {
            history.replaceState(history.state, "", window.location.pathname + window.location.search);
        }
        entry.focus();
    }

    function syncEntry() {
        entry.hidden = !isCurrentUserAdmin();
        if (!entry.hidden && window.location.hash === panelHash) openPanel();
    }

    form.addEventListener("submit", event => {
        event.preventDefault();
        run(async () => {
            const result = await request("", { method: "POST", body: JSON.stringify({ name: phone.value.trim() }) });
            showDelivery(await result.json());
            phone.value = "";
            status.textContent = "已生成配套的 APK 和开通码。";
            await refresh();
        }, "正在生成 APK…");
    });
    document.getElementById("android-copy").addEventListener("click", async () => {
        if (!current) return;
        try {
            await navigator.clipboard.writeText(code.value);
            status.textContent = "开通码已复制。";
        } catch (_) {
            code.select();
            if (isAndroidApp) {
                status.textContent = document.execCommand("copy") ? "开通码已复制。" : "长按开通码，然后点「复制」。";
            } else status.textContent = "开通码已选中，按 Ctrl+C 复制。";
        }
    });
    document.getElementById("android-download").addEventListener("click", () => run(async () => {
        const item = current;
        if (!item) return;
        const response = await request("/" + item.id + "/apk");
        const file = await response.blob();
        if (await window.musicCloudAndroidUI?.saveFile(file, item.filename)) return;
        const url = URL.createObjectURL(file);
        const link = document.createElement("a");
        link.href = url;
        link.download = item.filename;
        link.click();
        setTimeout(() => URL.revokeObjectURL(url), 10_000);
    }));
    document.getElementById("android-refresh").addEventListener("click", load);
    document.getElementById("admin-android-btn").addEventListener("click", openPanel);
    entry.addEventListener("click", openPanel);
    close.addEventListener("click", closePanel);
    modal.addEventListener("click", event => {
        event.stopPropagation();
        if (event.target === modal) closePanel();
    });
    document.addEventListener("keydown", event => {
        if (event.key === "Escape" && modal.classList.contains("show")) closePanel();
    });
    document.addEventListener("musiccloud:profile-loaded", syncEntry);
    window.addEventListener("hashchange", syncEntry);
    syncEntry();
})();
