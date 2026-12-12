import { initializeApp } from "https://www.gstatic.com/firebasejs/11.6.1/firebase-app.js";
import {
    getAuth,
    GoogleAuthProvider,
    onAuthStateChanged,
    signInWithPopup,
    signInWithRedirect,
    reauthenticateWithPopup,
    reauthenticateWithRedirect,
    getRedirectResult,
    deleteUser,
    signOut as firebaseSignOut
} from "https://www.gstatic.com/firebasejs/11.6.1/firebase-auth.js";
import {
    getFirestore,
    collection,
    doc,
    getDoc,
    getDocs,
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

    // Google Drive OAuth2 (short-lived token cached in sessionStorage for current browser session)
    const DRIVE_TOKEN_STORAGE_KEY = "tranhsondau_drive_token_v1";
    const DRIVE_REDIRECT_FLAG_KEY = "tranhsondau_drive_redirect_pending_v1";
    let driveAccessToken = "";
    let driveTokenExpiresAt = 0;
    let gisScriptPromise = null;
    let tokenClient = null;
    let pendingDriveCallback = null;
    let pendingAuthError = "";

    function loadSavedDriveToken() {
        try {
            const raw = sessionStorage.getItem(DRIVE_TOKEN_STORAGE_KEY);
            if (!raw) return;
            const parsed = JSON.parse(raw);
            if (parsed?.token && Number(parsed.expiresAt) > Date.now() + 30000) {
                driveAccessToken = String(parsed.token);
                driveTokenExpiresAt = Number(parsed.expiresAt);
            } else {
                sessionStorage.removeItem(DRIVE_TOKEN_STORAGE_KEY);
            }
        } catch (_) {}
    }

    function saveDriveToken(token, expiresInSec = 3300) {
        driveAccessToken = String(token || "");
        driveTokenExpiresAt = driveAccessToken ? Date.now() + Math.max(300, Number(expiresInSec) || 3300) * 1000 : 0;
        try {
            if (driveAccessToken) {
                sessionStorage.setItem(
                    DRIVE_TOKEN_STORAGE_KEY,
                    JSON.stringify({ token: driveAccessToken, expiresAt: driveTokenExpiresAt })
                );
            } else {
                sessionStorage.removeItem(DRIVE_TOKEN_STORAGE_KEY);
            }
        } catch (_) {}
    }

    loadSavedDriveToken();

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
        if (currentIsAdmin && driveAccessToken && Date.now() < driveTokenExpiresAt - 30000) {
            window.__onDriveStatusChanged?.(true, "");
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
            script.onerror = () => {
                gisScriptPromise = null;
                reject(new Error("Không tải được Google Identity Services."));
            };
            document.head.appendChild(script);
        });
        return gisScriptPromise;
    }

    function createDriveAuthProvider() {
        const provider = new GoogleAuthProvider();
        provider.addScope(DRIVE_SCOPE);
        const params = {
            prompt: "consent",
            include_granted_scopes: "true"
        };
        if (currentUser?.email) {
            params.login_hint = currentUser.email;
        }
        provider.setCustomParameters(params);
        return provider;
    }

    async function requestDriveTokenViaFirebasePopup() {
        const provider = createDriveAuthProvider();
        try {
            const result = currentUser
                ? await reauthenticateWithPopup(currentUser, provider)
                : await signInWithPopup(auth, provider);
            const cred = GoogleAuthProvider.credentialFromResult(result);
            if (!cred?.accessToken) {
                throw new Error("Không nhận được mã truy cập Google Drive từ Google.");
            }
            saveDriveToken(cred.accessToken, 3300);
            return driveAccessToken;
        } catch (err) {
            const code = err?.code || "";
            if (code === "auth/popup-blocked" || code === "auth/operation-not-supported-in-this-environment") {
                try {
                    sessionStorage.setItem(DRIVE_REDIRECT_FLAG_KEY, "1");
                } catch (_) {}
                if (currentUser) {
                    await reauthenticateWithRedirect(currentUser, provider);
                } else {
                    await signInWithRedirect(auth, provider);
                }
                throw new Error("Đang chuyển hướng sang Google để cấp quyền Drive...");
            }
            if (code === "auth/popup-closed-by-user" || code === "auth/cancelled-popup-request") {
                throw new Error("Đã hủy cửa sổ cấp quyền Google Drive.");
            }
            if (code === "auth/user-mismatch") {
                throw new Error(
                    `Vui lòng chọn đúng tài khoản đang đăng nhập (${currentUser?.email || "hiện tại"}) để kết nối Google Drive.`
                );
            }
            if (code === "auth/unauthorized-domain") {
                throw new Error(
                    `Tên miền "${window.location.hostname}" chưa có trong Authorized domains của Firebase Authentication.`
                );
            }
            throw new Error(err?.message || "Chưa kết nối được Google Drive.");
        }
    }

    async function requestDriveTokenViaGis(interactive = true) {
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
                            saveDriveToken(resp.access_token, Number(resp.expires_in) || 3300);
                            cb.resolve(driveAccessToken);
                        } else {
                            cb.reject(new Error(resp?.error_description || resp?.error || "Chưa cấp quyền Google Drive."));
                        }
                    },
                    error_callback: (err) => {
                        const cb = pendingDriveCallback;
                        pendingDriveCallback = null;
                        if (cb) {
                            cb.reject(
                                new Error(
                                    err?.type === "popup_closed"
                                        ? "Đã đóng cửa sổ cấp quyền Google Drive."
                                        : (err?.message || "Hãy đăng nhập tài khoản Google trước để kết nối Google Drive 1 chạm.")
                                )
                            );
                        }
                    }
                });
            }
            pendingDriveCallback = { resolve, reject };
            tokenClient.requestAccessToken({ prompt: interactive ? "consent" : "" });
        });
    }

    async function ensureDriveAccessToken(interactive = true) {
        if (driveAccessToken && Date.now() < driveTokenExpiresAt - 30000) {
            return driveAccessToken;
        }
        // Prefer Firebase Auth OAuth popup when signed in (works seamlessly on Vercel/Netlify
        // without needing separate Google Cloud Authorized JavaScript origins).
        if (currentUser) {
            return requestDriveTokenViaFirebasePopup();
        }
        return requestDriveTokenViaGis(interactive);
    }

    function formatDriveHttpError(status, rawText) {
        let apiMsg = "";
        let reason = "";
        try {
            const parsed = JSON.parse(rawText || "{}");
            apiMsg = parsed?.error?.message || "";
            reason = parsed?.error?.errors?.[0]?.reason || parsed?.error?.status || "";
        } catch (_) {
            apiMsg = String(rawText || "").slice(0, 140);
        }
        const combined = `${reason} ${apiMsg}`.toLowerCase();
        if (status === 401) {
            saveDriveToken("");
            return "Phiên Google Drive đã hết hạn. Vui lòng nhấn Kết nối Google Drive lại.";
        }
        if (
            status === 403 &&
            (combined.includes("accessnotconfigured") ||
                combined.includes("has not been used") ||
                combined.includes("service_disabled") ||
                combined.includes("drive api"))
        ) {
            return "Google Drive API chưa được bật trên Google Cloud (dự án gen-lang-client-0687041618). Hãy bật 'Google Drive API' trong Google Cloud Console rồi thử lại.";
        }
        if (status === 403 && combined.includes("insufficient")) {
            saveDriveToken("");
            return "Tài khoản chưa cấp đủ quyền Google Drive. Vui lòng nhấn Kết nối lại và tích chọn cho phép Google Drive.";
        }
        if (status === 403 && combined.includes("quota")) {
            return "Bộ nhớ Google Drive đã đầy hoặc vượt giới hạn lượt truy cập.";
        }
        return `Google Drive lỗi (${status}): ${apiMsg || "Không thể kết nối máy chủ Google Drive."}`;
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
            throw new Error(formatDriveHttpError(res.status, txt));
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
            headers: { "Content-Type": "application/json; charset=UTF-8" },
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

    async function driveCreateMultipartRelated(token, metadata, contentBlob, contentType) {
        const boundary = "tranhsondau_" + Date.now().toString(36) + "_" + Math.random().toString(36).slice(2, 8);
        const metaPart =
            `--${boundary}\r\n` +
            `Content-Type: application/json; charset=UTF-8\r\n\r\n` +
            `${JSON.stringify(metadata)}\r\n` +
            `--${boundary}\r\n` +
            `Content-Type: ${contentType || "application/octet-stream"}\r\n\r\n`;
        const closePart = `\r\n--${boundary}--`;
        const multipartBody = new Blob([metaPart, contentBlob, closePart], {
            type: `multipart/related; boundary=${boundary}`
        });

        return driveApiJson("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart&fields=id", token, {
            method: "POST",
            headers: {
                "Content-Type": `multipart/related; boundary=${boundary}`
            },
            body: multipartBody
        });
    }

    async function driveUpdateMedia(token, existingFileId, contentBlob, contentType) {
        return driveApiJson(
            `https://www.googleapis.com/upload/drive/v3/files/${existingFileId}?uploadType=media&fields=id`,
            token,
            {
                method: "PATCH",
                headers: {
                    "Content-Type": contentType || "application/json; charset=UTF-8"
                },
                body: contentBlob
            }
        );
    }

    async function drivePushOrdersWeb(ordersJsonStr) {
        try {
            const token = await ensureDriveAccessToken(true);
            const list = JSON.parse(ordersJsonStr || "[]");
            const rootId = await driveFindOrCreateFolder(token, DRIVE_ROOT_FOLDER);
            let imgFolderId = null;

            const updatedOrders = [];
            for (const item of list) {
                const copy = { ...item };
                if (copy.imageData && String(copy.imageData).startsWith("data:image/")) {
                    try {
                        if (!imgFolderId) {
                            imgFolderId = await driveFindOrCreateFolder(token, DRIVE_IMG_FOLDER, rootId);
                        }
                        const { blob, mimeType } = base64DataUrlToBlob(copy.imageData);
                        const ext = mimeType.includes("png") ? "png" : mimeType.includes("webp") ? "webp" : "jpg";
                        const fileName = `tranh_${copy.id || Date.now()}.${ext}`;
                        const uploaded = await driveCreateMultipartRelated(
                            token,
                            { name: fileName, parents: [imgFolderId] },
                            blob,
                            mimeType
                        );
                        if (uploaded?.id) {
                            await driveApiJson(
                                `https://www.googleapis.com/drive/v3/files/${uploaded.id}/permissions`,
                                token,
                                {
                                    method: "POST",
                                    headers: { "Content-Type": "application/json; charset=UTF-8" },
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
            const backupBlob = new Blob([backupPayload], { type: "application/json; charset=UTF-8" });
            const existingBackupId = await driveFindFile(token, DRIVE_BACKUP_FILE, rootId);
            if (existingBackupId) {
                await driveUpdateMedia(token, existingBackupId, backupBlob, "application/json; charset=UTF-8");
            } else {
                await driveCreateMultipartRelated(
                    token,
                    { name: DRIVE_BACKUP_FILE, parents: [rootId] },
                    backupBlob,
                    "application/json; charset=UTF-8"
                );
            }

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
            if (!res.ok) {
                const txt = await res.text().catch(() => "");
                throw new Error(formatDriveHttpError(res.status, txt));
            }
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

        cloudDeleteArtist(targetUid, email, displayName, deleteOrders) {
            if (!currentUser || !currentIsAdmin) return;
            (async () => {
                try {
                    const safeUid = String(targetUid || "").trim();
                    const safeEmail = String(email || "").trim().toLowerCase();
                    const label = String(displayName || "").trim() || safeEmail || "họa sĩ";
                    if (!ID_REGEX.test(safeUid)) return;
                    if (safeUid === currentUser.uid) {
                        window.showToast?.("Vui lòng dùng mục Xóa tài khoản để xóa tài khoản đang đăng nhập.", "warning");
                        return;
                    }
                    if (safeEmail === String(cfg.bootstrappedAdminEmail || "").toLowerCase()) {
                        window.showToast?.("Không thể xóa tài khoản Quản trị gốc.", "warning");
                        return;
                    }

                    if (Boolean(deleteOrders)) {
                        const qOrders = query(collection(db, "orders"), where("artistId", "==", safeUid));
                        const snap = await getDocs(qOrders);
                        const docs = snap.docs;
                        for (let i = 0; i < docs.length; i += 200) {
                            const batch = writeBatch(db);
                            docs.slice(i, i + 200).forEach((d) => batch.delete(d.ref));
                            await batch.commit();
                        }
                    }

                    try {
                        await deleteDoc(doc(db, "admins", safeUid));
                    } catch (_) {}

                    await deleteDoc(doc(db, "users", safeUid));
                    window.showToast?.(
                        deleteOrders
                            ? `Đã xóa tài khoản và toàn bộ đơn của ${label}`
                            : `Đã xóa tài khoản ${label}`,
                        "success"
                    );
                } catch (err) {
                    console.error("[WebPlatform] cloudDeleteArtist error:", err);
                    window.__onCloudError?.("Không thể xóa tài khoản: " + (err?.message || "Lỗi quyền"));
                }
            })();
        },

        cloudDeleteOwnAccount(deleteOrders) {
            if (!currentUser) return;
            (async () => {
                const user = currentUser;
                const uid = user.uid;
                const isAdmin = currentIsAdmin;
                try {
                    stopFirestoreListeners();

                    if (Boolean(deleteOrders)) {
                        const qOrders = isAdmin
                            ? query(collection(db, "orders"), where("artistId", "==", uid))
                            : query(collection(db, "orders"), where("artistId", "==", uid), where("paid", "==", false));
                        const snap = await getDocs(qOrders);
                        const docs = snap.docs;
                        for (let i = 0; i < docs.length; i += 200) {
                            const batch = writeBatch(db);
                            docs.slice(i, i + 200).forEach((d) => batch.delete(d.ref));
                            await batch.commit();
                        }
                    }

                    try {
                        await deleteDoc(doc(db, "admins", uid));
                    } catch (_) {}

                    await deleteDoc(doc(db, "users", uid));

                    try {
                        await deleteUser(user);
                    } catch (authErr) {
                        if (authErr?.code === "auth/requires-recent-login") {
                            try {
                                const reauthProvider = new GoogleAuthProvider();
                                if (user.email) reauthProvider.setCustomParameters({ login_hint: user.email });
                                await reauthenticateWithPopup(user, reauthProvider);
                                await deleteUser(user);
                            } catch (_) {
                                // Profile already deleted; proceed to sign out cleanly
                            }
                        }
                    }

                    setGuestSaved(false);
                    saveDriveToken("");
                    currentUser = null;
                    currentIsAdmin = false;
                    window.__onCloudSignedOut?.();
                    await firebaseSignOut(auth).catch(() => {});
                    showAuthOverlay(true, false, "");
                    window.showToast?.("Đã xóa tài khoản thành công.", "success");
                } catch (err) {
                    console.error("[WebPlatform] cloudDeleteOwnAccount error:", err);
                    window.__onCloudError?.("Không thể xóa tài khoản: " + (err?.message || "Vui lòng thử lại."));
                    if (auth.currentUser) {
                        syncUserProfileAndStartListeners(auth.currentUser);
                    }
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
            saveDriveToken("");
            currentUser = null;
            currentIsAdmin = false;
            window.__onCloudSignedOut?.();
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
            return Boolean(currentIsAdmin && driveAccessToken && Date.now() < driveTokenExpiresAt - 30000);
        },

        driveConnect() {
            if (!currentUser || !currentIsAdmin) {
                window.__onDriveStatusChanged?.(false, "Chỉ quản trị viên mới được đồng bộ Google Drive.");
                return;
            }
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
            saveDriveToken("");
            window.__onDriveStatusChanged?.(false, "Đã ngắt kết nối Google Drive.");
        },

        drivePushOrders(ordersJson) {
            if (!currentUser || !currentIsAdmin) {
                window.__onDrivePushResult?.(false, null, "Chỉ quản trị viên mới được đồng bộ Google Drive.");
                return;
            }
            drivePushOrdersWeb(ordersJson);
        },

        drivePullOrders() {
            if (!currentUser || !currentIsAdmin) {
                window.__onDrivePullResult?.(false, null, "Chỉ quản trị viên mới được đồng bộ Google Drive.");
                return;
            }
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
    function wireAndroidApkDownloadUi() {
        const menuApk = document.getElementById("menuDownloadAndroidApk");
        const syncCard = document.getElementById("androidApkDownloadCard");
        if (menuApk) {
            menuApk.classList.remove("hidden");
            menuApk.addEventListener("click", () => {
                document.getElementById("topMenuBackdrop")?.click();
            });
        }
        if (syncCard) {
            syncCard.classList.remove("hidden");
        }
    }

    function bindWebAuthOverlayEvents() {
        document.getElementById("btnWebGoogleSignIn")?.addEventListener("click", handleGoogleSignInClick);
        document.getElementById("btnWebGuestMode")?.addEventListener("click", enterGuestMode);
        wirePwaInstallButton();
        wireAndroidApkDownloadUi();
    }

    function startWebAuthLifecycle() {
        if (authInitialized) return;
        authInitialized = true;
        bindWebAuthOverlayEvents();
        registerServiceWorker();
        // Preload GIS non-blocking in background so Guest mode Drive connect stays synchronous
        loadGisScript().catch(() => {});

        getRedirectResult(auth)
            .then((result) => {
                let wasDriveRedirect = false;
                try {
                    wasDriveRedirect = sessionStorage.getItem(DRIVE_REDIRECT_FLAG_KEY) === "1";
                    sessionStorage.removeItem(DRIVE_REDIRECT_FLAG_KEY);
                } catch (_) {}
                if (result) {
                    const cred = GoogleAuthProvider.credentialFromResult(result);
                    if (cred?.accessToken && wasDriveRedirect) {
                        saveDriveToken(cred.accessToken, 3300);
                        window.__onDriveStatusChanged?.(true, "Đã kết nối Google Drive thành công!");
                    }
                }
            })
            .catch((err) => {
                try {
                    sessionStorage.removeItem(DRIVE_REDIRECT_FLAG_KEY);
                } catch (_) {}
                if (err?.code === "auth/unauthorized-domain") {
                    pendingAuthError = `Tên miền "${window.location.hostname}" chưa được ủy quyền trong Firebase Authentication.`;
                    showAuthOverlay(true, false, pendingAuthError);
                } else if (err?.message) {
                    pendingAuthError = "Đăng nhập Google thất bại: " + err.message;
                    showAuthOverlay(true, false, pendingAuthError);
                }
            });

        onAuthStateChanged(auth, (user) => {
            if (user) {
                pendingAuthError = "";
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
                    window.__onCloudSignedOut?.();
                    showAuthOverlay(true, false, pendingAuthError);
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
