import { initializeApp } from "https://www.gstatic.com/firebasejs/11.6.1/firebase-app.js";
import {
    getAuth,
    GoogleAuthProvider,
    onAuthStateChanged,
    signInWithPopup,
    signInWithRedirect,
    getRedirectResult,
    signOut as firebaseSignOut
} from "https://www.gstatic.com/firebasejs/11.6.1/firebase-auth.js";
import {
    getFirestore,
    collection,
    doc,
    getDoc,
    setDoc,
    updateDoc,
    deleteDoc,
    query,
    where,
    onSnapshot,
    writeBatch,
    serverTimestamp
} from "https://www.gstatic.com/firebasejs/11.6.1/firebase-firestore.js";

/**
 * Cross-platform Web / PWA adapter for Tranh Sơn Dầu.
 * Mirrors Android NativeBridge 1:1 for Firebase Auth, named Cloud Firestore,
 * Google Drive API v3 (OAuth2), Guest preview mode, and PWA installation.
 */
(function initWebPlatform() {
    if (window.AndroidBridge) return;

    const cfg = window.__TRANHSONDAU_WEB_CONFIG;
    if (!cfg || !cfg.firebase || !cfg.firestoreDatabaseId) {
        console.error("[WebPlatform] Missing __TRANHSONDAU_WEB_CONFIG");
        return;
    }

    const GUEST_STORAGE_KEY = "tranhsondau_web_guest_v1";
    const DRIVE_SCOPE = "https://www.googleapis.com/auth/drive.file";
    const DRIVE_ROOT_FOLDER = "QuanLyDonTranhSonDau";
    const DRIVE_IMG_FOLDER = "AnhTranhMau";
    const DRIVE_BACKUP_FILE = "orders_backup.json";
    const ID_REGEX = /^[a-zA-Z0-9_\-]{1,128}$/;
    const ALLOWED_STATUSES = new Set([
        "Đang vẽ",
        "Chờ duyệt",
        "Khách báo sửa",
        "Hoàn thành",
        "Đã giao"
    ]);
    const MAX_IMAGE_CHARS = 255000;

    const app = initializeApp(cfg.firebase);
    const auth = getAuth(app);
    const db = getFirestore(app, cfg.firestoreDatabaseId);
    const googleProvider = new GoogleAuthProvider();
    googleProvider.setCustomParameters({ prompt: "select_account" });

    let currentUser = null;
    let currentIsAdmin = false;
    let unsubOrders = null;
    let unsubArtists = null;
    let unsubAdmins = null;
    let latestOrders = [];
    let latestArtists = [];
    let latestAdminUids = new Set();
    let listenersReady = false;
    let authInitialized = false;

    // Google Drive OAuth2 (browser token held in memory; re-requested cleanly on demand)
    let driveAccessToken = "";
    let driveTokenExpiresAt = 0;
    let gisScriptPromise = null;
    let tokenClient = null;
    let pendingDriveCallback = null;

    // PWA install prompt
    let deferredInstallPrompt = null;

    function isGuestSaved() {
        try {
            return sessionStorage.getItem(GUEST_STORAGE_KEY) === "1";
        } catch (_) {
            return false;
        }
    }

    function setGuestSaved(active) {
        try {
            if (active) sessionStorage.setItem(GUEST_STORAGE_KEY, "1");
            else sessionStorage.removeItem(GUEST_STORAGE_KEY);
        } catch (_) {}
    }

    function isBootstrappedAdmin(user) {
        if (!user || !user.email) return false;
        return (
            user.email.toLowerCase() === String(cfg.bootstrappedAdminEmail || "").toLowerCase() &&
            Boolean(user.emailVerified)
        );
    }

    function sanitizeOrderId(rawId) {
        const cleaned = String(rawId || "").trim().replace(/[^a-zA-Z0-9_\-]/g, "_");
        if (cleaned && ID_REGEX.test(cleaned)) return cleaned.slice(0, 128);
        return "ord_" + Date.now() + "_" + Math.random().toString(36).slice(2, 8);
    }

    function clampNum(val, min, max) {
        const n = Number(val);
        if (!Number.isFinite(n)) return 0;
        return Math.min(max, Math.max(min, n));
    }

    function buildCreateOrderPayload(obj, uid, user, isAdmin) {
        const rawArtistId = String(obj.artistId || "").trim();
        const effectiveArtistId = isAdmin && ID_REGEX.test(rawArtistId) ? rawArtistId : uid;
        const defaultName = (
            (user.displayName && user.displayName.trim()) ||
            (user.email && user.email.split("@")[0].trim()) ||
            "Họa sĩ"
        ).slice(0, 100);
        const rawArtistName = String(obj.artistName || "").trim();
        const artistName = (
            isAdmin && effectiveArtistId !== uid && rawArtistName ? rawArtistName : defaultName
        ).slice(0, 100) || "Họa sĩ";
        const rawArtistEmail = String(obj.artistEmail || "").trim();
        const artistEmail = (
            isAdmin && effectiveArtistId !== uid && rawArtistEmail ? rawArtistEmail : (user.email || "")
        ).slice(0, 160);

        const rawStatus = String(obj.status || "Đang vẽ");
        const status = ALLOWED_STATUSES.has(rawStatus) ? rawStatus : "Đang vẽ";
        const rawImg = String(obj.imageData || "");

        const payload = {
            artistId: effectiveArtistId,
            artistName,
            artistEmail,
            orderDate: String(obj.orderDate || "").slice(0, 20),
            deadline: String(obj.deadline || "").slice(0, 20),
            paintingTitle: (String(obj.paintingTitle || "").trim() || "Tranh sơn dầu").slice(0, 200),
            lengthCm: clampNum(obj.lengthCm, 0, 10000),
            widthCm: clampNum(obj.widthCm, 0, 10000),
            phone: String(obj.phone || "").trim().slice(0, 40),
            address: String(obj.address || "").trim().slice(0, 300),
            status,
            revisionNote: String(obj.revisionNote || "").trim().slice(0, 500),
            paid: Boolean(obj.isPaid ?? obj.paid ?? false),
            paidDate: String(obj.paidDate || "").slice(0, 20),
            paidBatchId: String(obj.paidBatchId || "").slice(0, 128),
            paidBatchLabel: String(obj.paidBatchLabel || "").slice(0, 120),
            createdAt: serverTimestamp(),
            updatedAt: serverTimestamp()
        };
        if (rawImg && rawImg.length <= MAX_IMAGE_CHARS) {
            payload.imageData = rawImg;
        }
        return payload;
    }

    function buildUpdateOrderPayload(obj, user) {
        const rawStatus = String(obj.status || "Đang vẽ");
        const status = ALLOWED_STATUSES.has(rawStatus) ? rawStatus : "Đang vẽ";
        const fallbackName = (
            (user.displayName && user.displayName.trim()) ||
            (user.email && user.email.split("@")[0].trim()) ||
            "Họa sĩ"
        ).slice(0, 100);
        const artistName = (String(obj.artistName || "").trim() || fallbackName).slice(0, 100);
        const artistEmail = (String(obj.artistEmail || "").trim() || user.email || "").slice(0, 160);
        const rawImg = String(obj.imageData || "");

        const payload = {
            artistName,
            artistEmail,
            orderDate: String(obj.orderDate || "").slice(0, 20),
            deadline: String(obj.deadline || "").slice(0, 20),
            paintingTitle: (String(obj.paintingTitle || "").trim() || "Tranh sơn dầu").slice(0, 200),
            lengthCm: clampNum(obj.lengthCm, 0, 10000),
            widthCm: clampNum(obj.widthCm, 0, 10000),
            phone: String(obj.phone || "").trim().slice(0, 40),
            address: String(obj.address || "").trim().slice(0, 300),
            status,
            revisionNote: String(obj.revisionNote || "").trim().slice(0, 500),
            paid: Boolean(obj.isPaid ?? obj.paid ?? false),
            paidDate: String(obj.paidDate || "").slice(0, 20),
            paidBatchId: String(obj.paidBatchId || "").slice(0, 128),
            paidBatchLabel: String(obj.paidBatchLabel || "").slice(0, 120),
            updatedAt: serverTimestamp()
        };
        if (rawImg.length <= MAX_IMAGE_CHARS) {
            payload.imageData = rawImg;
        }
        return payload;
    }

    function stopFirestoreListeners() {
        if (typeof unsubOrders === "function") unsubOrders();
        if (typeof unsubArtists === "function") unsubArtists();
        if (typeof unsubAdmins === "function") unsubAdmins();
        unsubOrders = null;
        unsubArtists = null;
        unsubAdmins = null;
        listenersReady = false;
    }

    function emitCloudState() {
        if (!currentUser || !listenersReady) return;
        const adminEmail = String(cfg.bootstrappedAdminEmail || "").toLowerCase();
        const artistsPayload = latestArtists.map((a) => ({
            uid: a.uid,
            displayName: a.displayName,
            email: a.email,
            photoUrl: a.photoUrl || "",
            isAdmin:
                a.email.toLowerCase() === adminEmail ||
                latestAdminUids.has(a.uid)
        }));

        const payload = {
            ready: true,
            user: {
                uid: currentUser.uid,
                displayName: currentUser.displayName || currentUser.email?.split("@")[0] || "Họa sĩ",
                email: currentUser.email || "",
                photoUrl: currentUser.photoURL || "",
                isAdmin: currentIsAdmin
            },
            orders: latestOrders,
            artists: artistsPayload
        };
        if (typeof window.__onCloudStateUpdated === "function") {
            window.__onCloudStateUpdated(payload);
        }
    }

    async function syncUserProfileAndStartListeners(user) {
        stopFirestoreListeners();
        currentUser = user;
        latestOrders = [];
        latestArtists = [];
        latestAdminUids = new Set();

        const uid = user.uid;
        const displayName = (
            (user.displayName && user.displayName.trim()) ||
            (user.email && user.email.split("@")[0].trim()) ||
            "Họa sĩ"
        ).slice(0, 100);
        const email = String(user.email || "").trim().slice(0, 160);
        const photoUrl = user.photoURL ? String(user.photoURL).trim().slice(0, 1000) : "";

        try {
            const userRef = doc(db, "users", uid);
            const snap = await getDoc(userRef);
            if (snap.exists()) {
                const updateData = {
                    displayName,
                    email,
                    updatedAt: serverTimestamp()
                };
                if (photoUrl) updateData.photoUrl = photoUrl;
                await updateDoc(userRef, updateData);
            } else {
                const createData = {
                    userId: uid,
                    displayName,
                    email,
                    role: "artist",
                    createdAt: serverTimestamp(),
                    updatedAt: serverTimestamp()
                };
                if (photoUrl) createData.photoUrl = photoUrl;
                await setDoc(userRef, createData);
            }

            if (isBootstrappedAdmin(user)) {
                currentIsAdmin = true;
            } else {
                try {
                    const adminSnap = await getDoc(doc(db, "admins", uid));
                    currentIsAdmin = adminSnap.exists();
                } catch (_) {
                    currentIsAdmin = false;
                }
            }
        } catch (err) {
            console.error("[WebPlatform] Profile sync failed:", err);
            if (typeof window.__onCloudError === "function") {
                window.__onCloudError("Không thể đồng bộ hồ sơ Cloud: " + (err?.message || "Lỗi mạng"));
            }
            return;
        }

        if (!currentUser || currentUser.uid !== uid) return;

        const ordersQuery = currentIsAdmin
            ? collection(db, "orders")
            : query(collection(db, "orders"), where("artistId", "==", uid));

        unsubOrders = onSnapshot(
            ordersQuery,
            (snapshot) => {
                const list = snapshot.docs.map((d) => {
                    const data = d.data({ serverTimestamps: "estimate" }) || {};
                    const ts = data.createdAt?.toMillis ? data.createdAt.toMillis() : Date.now();
                    return {
                        id: d.id,
                        artistId: data.artistId || "",
                        artistName: data.artistName || "",
                        artistEmail: data.artistEmail || "",
                        orderDate: data.orderDate || "",
                        deadline: data.deadline || "",
                        paintingTitle: data.paintingTitle || "Tranh sơn dầu",
                        lengthCm: Number(data.lengthCm) || 0,
                        widthCm: Number(data.widthCm) || 0,
                        phone: data.phone || "",
                        address: data.address || "",
                        status: data.status || "Đang vẽ",
                        revisionNote: data.revisionNote || "",
                        imageData: data.imageData || "",
                        isPaid: Boolean(data.paid),
                        paidDate: data.paidDate || "",
                        paidBatchId: data.paidBatchId || "",
                        paidBatchLabel: data.paidBatchLabel || "",
                        createdAt: ts
                    };
                });
                list.sort((a, b) => (b.createdAt || 0) - (a.createdAt || 0));
                latestOrders = list;
                listenersReady = true;
                emitCloudState();
            },
            (err) => {
                console.error("[WebPlatform] Orders snapshot error:", err);
                if (typeof window.__onCloudError === "function") {
                    window.__onCloudError("Lỗi đồng bộ đơn hàng: " + (err?.message || "Không đủ quyền"));
                }
            }
        );

        if (currentIsAdmin) {
            unsubArtists = onSnapshot(
                collection(db, "users"),
                (snapshot) => {
                    latestArtists = snapshot.docs
                        .map((d) => {
                            const data = d.data() || {};
                            return {
                                uid: d.id,
                                displayName: data.displayName || data.email || "Họa sĩ",
                                email: data.email || "",
                                photoUrl: data.photoUrl || ""
                            };
                        })
                        .sort((a, b) => a.displayName.localeCompare(b.displayName));
                    emitCloudState();
                },
                (err) => console.warn("[WebPlatform] Artists snapshot error:", err)
            );

            unsubAdmins = onSnapshot(
                collection(db, "admins"),
                (snapshot) => {
                    latestAdminUids = new Set(snapshot.docs.map((d) => d.id));
                    emitCloudState();
                },
                (err) => console.warn("[WebPlatform] Admins snapshot error:", err)
            );
        }
    }

    function showAuthOverlay(visible, loading = false, errorMsg = "") {
        if (typeof window.__setWebAuthOverlay === "function") {
            window.__setWebAuthOverlay(visible, loading, errorMsg);
        }
    }

    async function handleGoogleSignInClick() {
        showAuthOverlay(true, true, "");
        try {
            await signInWithPopup(auth, googleProvider);
            setGuestSaved(false);
            showAuthOverlay(false, false, "");
        } catch (err) {
            const code = err?.code || "";
            if (code === "auth/popup-blocked" || code === "auth/operation-not-supported-in-this-environment") {
                try {
                    await signInWithRedirect(auth, googleProvider);
                    return;
                } catch (redirErr) {
                    showAuthOverlay(true, false, "Không thể chuyển hướng đăng nhập Google: " + (redirErr?.message || ""));
                    return;
                }
            }
            if (code === "auth/popup-closed-by-user" || code === "auth/cancelled-popup-request") {
                showAuthOverlay(true, false, "");
                return;
            }
            if (code === "auth/unauthorized-domain") {
                showAuthOverlay(
                    true,
                    false,
                    `Tên miền "${window.location.hostname}" chưa được thêm vào Authorized domains trong Firebase Authentication.`
                );
                return;
            }
            showAuthOverlay(true, false, "Đăng nhập Google thất bại: " + (err?.message || "Vui lòng thử lại."));
        }
    }

    function enterGuestMode() {
        setGuestSaved(true);
        stopFirestoreListeners();
        currentUser = null;
        currentIsAdmin = false;
        showAuthOverlay(false, false, "");
        if (typeof window.__onGuestModeReady === "function") {
            window.__onGuestModeReady();
        }
    }

    /* =========================================================
       GOOGLE DRIVE OAUTH2 + REST API V3 TRỰC TIẾP TRÊN TRÌNH DUYỆT
       ========================================================= */
    function loadGisScript() {
        if (window.google?.accounts?.oauth2) return Promise.resolve();
        if (gisScriptPromise) return gisScriptPromise;
        gisScriptPromise = new Promise((resolve, reject) => {
            const script = document.createElement("script");
            script.src = "https://accounts.google.com/gsi/client";
            script.async = true;
            script.defer = true;
            script.onload = () => resolve();
            script.onerror = () => reject(new Error("Không tải được Google Identity Services."));
            document.head.appendChild(script);
        });
        return gisScriptPromise;
    }

    async function ensureDriveAccessToken(interactive = true) {
        if (driveAccessToken && Date.now() < driveTokenExpiresAt - 30000) {
            return driveAccessToken;
        }
        if (!cfg.googleDriveClientId) {
            throw new Error("Thiếu cấu hình Google Drive Client ID.");
        }
        await loadGisScript();
        return new Promise((resolve, reject) => {
            if (!tokenClient) {
                tokenClient = window.google.accounts.oauth2.initTokenClient({
                    client_id: cfg.googleDriveClientId,
                    scope: DRIVE_SCOPE,
                    callback: (resp) => {
                        const cb = pendingDriveCallback;
                        pendingDriveCallback = null;
                        if (!cb) return;
                        if (resp && resp.access_token) {
                            driveAccessToken = resp.access_token;
                            const expiresSec = Number(resp.expires_in) || 3500;
                            driveTokenExpiresAt = Date.now() + expiresSec * 1000;
                            cb.resolve(driveAccessToken);
                        } else {
                            cb.reject(new Error(resp?.error_description || resp?.error || "Chưa cấp quyền Google Drive."));
                        }
                    },
                    error_callback: (err) => {
                        const cb = pendingDriveCallback;
                        pendingDriveCallback = null;
                        if (cb) cb.reject(new Error(err?.message || "Đã hủy cấp quyền Google Drive."));
                    }
                });
            }
            pendingDriveCallback = { resolve, reject };
            tokenClient.requestAccessToken({ prompt: interactive ? "consent" : "" });
        });
    }

    async function driveApiJson(url, token, options = {}) {
        const res = await fetch(url, {
            ...options,
            headers: {
                Authorization: `Bearer ${token}`,
                ...(options.headers || {})
            }
        });
        if (!res.ok) {
            const txt = await res.text().catch(() => "");
            if (res.status === 401) {
                driveAccessToken = "";
                driveTokenExpiresAt = 0;
            }
            throw new Error(`Google Drive lỗi (${res.status}): ${txt.slice(0, 120)}`);
        }
        const text = await res.text();
        return text ? JSON.parse(text) : {};
    }

    async function driveFindOrCreateFolder(token, name, parentId = null) {
        let q = `name='${name.replace(/'/g, "\\'")}' and mimeType='application/vnd.google-apps.folder' and trashed=false`;
        if (parentId) q += ` and '${parentId}' in parents`;
        const searchUrl = `https://www.googleapis.com/drive/v3/files?q=${encodeURIComponent(q)}&fields=files(id,name)&pageSize=1`;
        const found = await driveApiJson(searchUrl, token);
        if (found?.files?.length > 0) return found.files[0].id;

        const meta = {
            name,
            mimeType: "application/vnd.google-apps.folder"
        };
        if (parentId) meta.parents = [parentId];
        const created = await driveApiJson("https://www.googleapis.com/drive/v3/files?fields=id", token, {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify(meta)
        });
        return created.id;
    }

    async function driveFindFile(token, name, parentId) {
        const q = `name='${name.replace(/'/g, "\\'")}' and '${parentId}' in parents and trashed=false`;
        const searchUrl = `https://www.googleapis.com/drive/v3/files?q=${encodeURIComponent(q)}&fields=files(id,name)&pageSize=1`;
        const found = await driveApiJson(searchUrl, token);
        return found?.files?.[0]?.id || null;
    }

    function base64DataUrlToBlob(dataUrl) {
        const match = String(dataUrl).match(/^data:(image\/[a-zA-Z0-9.+-]+);base64,(.+)$/);
        const mimeType = match ? match[1] : "image/jpeg";
        const b64 = match ? match[2] : dataUrl;
        const binStr = atob(b64);
        const bytes = new Uint8Array(binStr.length);
        for (let i = 0; i < binStr.length; i++) bytes[i] = binStr.charCodeAt(i);
        return { blob: new Blob([bytes], { type: mimeType }), mimeType };
    }

    async function driveUploadMultipart(token, metadata, contentBlob, existingFileId = null) {
        const form = new FormData();
        form.append("metadata", new Blob([JSON.stringify(metadata)], { type: "application/json; charset=UTF-8" }));
        form.append("file", contentBlob);

        const url = existingFileId
            ? `https://www.googleapis.com/upload/drive/v3/files/${existingFileId}?uploadType=multipart&fields=id`
            : "https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart&fields=id";
        return driveApiJson(url, token, {
            method: existingFileId ? "PATCH" : "POST",
            body: form
        });
    }

    async function drivePushOrdersWeb(ordersJsonStr) {
        try {
            const token = await ensureDriveAccessToken(true);
            const list = JSON.parse(ordersJsonStr || "[]");
            const rootId = await driveFindOrCreateFolder(token, DRIVE_ROOT_FOLDER);
            const imgFolderId = await driveFindOrCreateFolder(token, DRIVE_IMG_FOLDER, rootId);

            const updatedOrders = [];
            for (const item of list) {
                const copy = { ...item };
                if (copy.imageData && String(copy.imageData).startsWith("data:image/")) {
                    try {
                        const { blob, mimeType } = base64DataUrlToBlob(copy.imageData);
                        const ext = mimeType.includes("png") ? "png" : mimeType.includes("webp") ? "webp" : "jpg";
                        const fileName = `tranh_${copy.id || Date.now()}.${ext}`;
                        const uploaded = await driveUploadMultipart(
                            token,
                            { name: fileName, parents: [imgFolderId] },
                            blob
                        );
                        if (uploaded?.id) {
                            await driveApiJson(
                                `https://www.googleapis.com/drive/v3/files/${uploaded.id}/permissions`,
                                token,
                                {
                                    method: "POST",
                                    headers: { "Content-Type": "application/json" },
                                    body: JSON.stringify({ role: "reader", type: "anyone" })
                                }
                            ).catch(() => {});
                            copy.imageData = `https://lh3.googleusercontent.com/d/${uploaded.id}=s0`;
                        }
                    } catch (imgErr) {
                        console.warn("[WebPlatform] Skip Drive image upload:", imgErr);
                    }
                }
                updatedOrders.push(copy);
            }

            const backupPayload = JSON.stringify({
                ok: true,
                updatedAt: new Date().toISOString(),
                orders: updatedOrders
            });
            const backupBlob = new Blob([backupPayload], { type: "application/json" });
            const existingBackupId = await driveFindFile(token, DRIVE_BACKUP_FILE, rootId);
            await driveUploadMultipart(
                token,
                existingBackupId
                    ? { name: DRIVE_BACKUP_FILE }
                    : { name: DRIVE_BACKUP_FILE, parents: [rootId] },
                backupBlob,
                existingBackupId
            );

            window.__onDrivePushResult?.(
                true,
                JSON.stringify(updatedOrders),
                `Đã đồng bộ ${updatedOrders.length} đơn & ảnh lên Google Drive!`
            );
        } catch (err) {
            console.error("[WebPlatform] Drive push failed:", err);
            window.__onDrivePushResult?.(false, null, err?.message || "Không thể đẩy dữ liệu lên Google Drive.");
        }
    }

    async function drivePullOrdersWeb() {
        try {
            const token = await ensureDriveAccessToken(true);
            const rootId = await driveFindOrCreateFolder(token, DRIVE_ROOT_FOLDER);
            const backupId = await driveFindFile(token, DRIVE_BACKUP_FILE, rootId);
            if (!backupId) {
                window.__onDrivePullResult?.(true, JSON.stringify({ orders: [] }), "");
                return;
            }
            const res = await fetch(
                `https://www.googleapis.com/drive/v3/files/${backupId}?alt=media`,
                { headers: { Authorization: `Bearer ${token}` } }
            );
            if (!res.ok) throw new Error(`Google Drive trả về mã ${res.status}`);
            const text = await res.text();
            window.__onDrivePullResult?.(true, text, "");
        } catch (err) {
            console.error("[WebPlatform] Drive pull failed:", err);
            window.__onDrivePullResult?.(false, null, err?.message || "Không thể tải dữ liệu từ Google Drive.");
        }
    }

    /* =========================================================
       MOUNT UNIFIED WEB PLATFORM BRIDGE (1:1 WITH AndroidBridge)
       ========================================================= */
    window.__webPlatformBridge = {
        cloudUpsertOrder(orderJson) {
            if (!currentUser) return;
            (async () => {
                try {
                    const obj = JSON.parse(orderJson);
                    const orderId = sanitizeOrderId(obj.id);
                    const ref = doc(db, "orders", orderId);
                    const snap = await getDoc(ref);
                    if (snap.exists()) {
                        await updateDoc(ref, buildUpdateOrderPayload(obj, currentUser));
                    } else {
                        await setDoc(ref, buildCreateOrderPayload(obj, currentUser.uid, currentUser, currentIsAdmin));
                    }
                } catch (err) {
                    console.error("[WebPlatform] cloudUpsertOrder error:", err);
                    window.__onCloudError?.("Không thể lưu đơn lên Cloud: " + (err?.message || "Lỗi quyền"));
                }
            })();
        },

        cloudUpsertOrdersBatch(ordersJsonArray) {
            if (!currentUser) return;
            (async () => {
                try {
                    const arr = JSON.parse(ordersJsonArray || "[]");
                    if (!Array.isArray(arr) || arr.length === 0) return;
                    const chunkSize = 200;
                    for (let i = 0; i < arr.length; i += chunkSize) {
                        const slice = arr.slice(i, i + chunkSize);
                        const batch = writeBatch(db);
                        for (const obj of slice) {
                            const orderId = sanitizeOrderId(obj.id);
                            const ref = doc(db, "orders", orderId);
                            const snap = await getDoc(ref);
                            if (snap.exists()) {
                                batch.update(ref, buildUpdateOrderPayload(obj, currentUser));
                            } else {
                                batch.set(ref, buildCreateOrderPayload(obj, currentUser.uid, currentUser, currentIsAdmin));
                            }
                        }
                        await batch.commit();
                    }
                } catch (err) {
                    console.error("[WebPlatform] cloudUpsertOrdersBatch error:", err);
                    window.__onCloudError?.("Không thể lưu hàng loạt lên Cloud: " + (err?.message || ""));
                }
            })();
        },

        cloudDeleteOrders(idsJsonArray) {
            if (!currentUser) return;
            (async () => {
                try {
                    const ids = JSON.parse(idsJsonArray || "[]");
                    const validIds = Array.from(new Set(ids.filter((id) => ID_REGEX.test(String(id || "")))));
                    for (let i = 0; i < validIds.length; i += 200) {
                        const batch = writeBatch(db);
                        validIds.slice(i, i + 200).forEach((id) => {
                            batch.delete(doc(db, "orders", id));
                        });
                        await batch.commit();
                    }
                } catch (err) {
                    console.error("[WebPlatform] cloudDeleteOrders error:", err);
                    window.__onCloudError?.("Không thể xóa đơn trên Cloud: " + (err?.message || ""));
                }
            })();
        },

        cloudSetAdminRole(uid, email, displayName, makeAdmin) {
            if (!currentUser || !currentIsAdmin) return;
            (async () => {
                try {
                    const safeUid = String(uid || "").trim();
                    if (!ID_REGEX.test(safeUid)) return;
                    const ref = doc(db, "admins", safeUid);
                    if (makeAdmin) {
                        await setDoc(ref, {
                            adminUid: safeUid,
                            email: String(email || "").trim().slice(0, 160),
                            displayName: (String(displayName || "").trim() || "Quản trị viên").slice(0, 100),
                            grantedBy: currentUser.uid,
                            createdAt: serverTimestamp()
                        });
                    } else {
                        await deleteDoc(ref);
                    }
                } catch (err) {
                    console.error("[WebPlatform] cloudSetAdminRole error:", err);
                    window.__onCloudError?.("Không thể cập nhật quyền quản trị: " + (err?.message || ""));
                }
            })();
        },

        cloudRefresh() {
            if (currentUser) {
                syncUserProfileAndStartListeners(currentUser);
            }
        },

        signOut() {
            stopFirestoreListeners();
            setGuestSaved(false);
            currentUser = null;
            currentIsAdmin = false;
            firebaseSignOut(auth)
                .catch(() => {})
                .finally(() => {
                    showAuthOverlay(true, false, "");
                });
        },

        requestSignIn() {
            showAuthOverlay(true, false, "");
        },

        isDriveConnected() {
            return Boolean(driveAccessToken && Date.now() < driveTokenExpiresAt - 30000);
        },

        driveConnect() {
            (async () => {
                try {
                    await ensureDriveAccessToken(true);
                    window.__onDriveStatusChanged?.(true, "Đã kết nối Google Drive thành công!");
                } catch (err) {
                    window.__onDriveStatusChanged?.(false, err?.message || "Chưa kết nối được Google Drive.");
                }
            })();
        },

        driveDisconnect() {
            if (driveAccessToken && window.google?.accounts?.oauth2?.revoke) {
                try {
                    window.google.accounts.oauth2.revoke(driveAccessToken, () => {});
                } catch (_) {}
            }
            driveAccessToken = "";
            driveTokenExpiresAt = 0;
            window.__onDriveStatusChanged?.(false, "Đã ngắt kết nối Google Drive.");
        },

        drivePushOrders(ordersJson) {
            drivePushOrdersWeb(ordersJson);
        },

        drivePullOrders() {
            drivePullOrdersWeb();
        }
    };

    /* =========================================================
       PWA INSTALL PROMPT & SERVICE WORKER
       ========================================================= */
    function isIosBrowserNotStandalone() {
        const ua = navigator.userAgent || "";
        const isIos = /iPad|iPhone|iPod/.test(ua) || (navigator.platform === "MacIntel" && navigator.maxTouchPoints > 1);
        const standalone = window.matchMedia?.("(display-mode: standalone)")?.matches || window.navigator.standalone === true;
        return isIos && !standalone;
    }

    function wirePwaInstallButton() {
        const btn = document.getElementById("menuInstallPwa");
        const label = document.getElementById("menuInstallPwaLabel");
        if (!btn) return;

        if (isIosBrowserNotStandalone()) {
            btn.classList.remove("hidden");
            if (label) label.textContent = "Thêm vào MH chính (iOS)";
        }

        btn.addEventListener("click", async () => {
            document.getElementById("topMenuBackdrop")?.click();
            if (deferredInstallPrompt) {
                deferredInstallPrompt.prompt();
                try {
                    await deferredInstallPrompt.userChoice;
                } catch (_) {}
                deferredInstallPrompt = null;
                btn.classList.add("hidden");
            } else if (isIosBrowserNotStandalone()) {
                window.alert('Trên iPhone/iPad: chạm biểu tượng Chia sẻ (↑) ở thanh Safari, sau đó chọn "Thêm vào MH chính".');
            }
        });
    }

    window.addEventListener("beforeinstallprompt", (e) => {
        e.preventDefault();
        deferredInstallPrompt = e;
        const btn = document.getElementById("menuInstallPwa");
        const label = document.getElementById("menuInstallPwaLabel");
        if (btn) btn.classList.remove("hidden");
        if (label) label.textContent = "Cài ứng dụng (PWA)";
    });

    window.addEventListener("appinstalled", () => {
        deferredInstallPrompt = null;
        document.getElementById("menuInstallPwa")?.classList.add("hidden");
    });

    function registerServiceWorker() {
        if ("serviceWorker" in navigator && (location.protocol === "https:" || location.hostname === "localhost" || location.hostname === "127.0.0.1")) {
            navigator.serviceWorker.register("./sw.js").catch((err) => {
                console.warn("[WebPlatform] Service Worker register skipped:", err);
            });
        }
    }

    /* =========================================================
       BOOTSTRAP AUTH OVERLAY & LISTENERS ONCE DOM IS READY
       ========================================================= */
    function bindWebAuthOverlayEvents() {
        document.getElementById("btnWebGoogleSignIn")?.addEventListener("click", handleGoogleSignInClick);
        document.getElementById("btnWebGuestMode")?.addEventListener("click", enterGuestMode);
        wirePwaInstallButton();
    }

    function startWebAuthLifecycle() {
        if (authInitialized) return;
        authInitialized = true;
        bindWebAuthOverlayEvents();
        registerServiceWorker();

        getRedirectResult(auth).catch((err) => {
            if (err?.code === "auth/unauthorized-domain") {
                showAuthOverlay(
                    true,
                    false,
                    `Tên miền "${window.location.hostname}" chưa được ủy quyền trong Firebase Authentication.`
                );
            }
        });

        onAuthStateChanged(auth, (user) => {
            if (user) {
                setGuestSaved(false);
                showAuthOverlay(false, false, "");
                syncUserProfileAndStartListeners(user);
            } else {
                stopFirestoreListeners();
                currentUser = null;
                currentIsAdmin = false;
                if (isGuestSaved()) {
                    enterGuestMode();
                } else {
                    showAuthOverlay(true, false, "");
                }
            }
        });
    }

    window.__onWebAppDomReady = startWebAuthLifecycle;
    if (document.readyState === "complete" || document.readyState === "interactive") {
        // Wait a tick so index.html DOMContentLoaded completes first
        setTimeout(() => {
            if (!authInitialized) startWebAuthLifecycle();
        }, 0);
    }
})();
