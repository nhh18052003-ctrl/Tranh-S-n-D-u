# Hướng dẫn xuất bản Website Tranh Sơn Dầu (PWA đa nền tảng)

Dự án đã được cấu hình sẵn ở **cả thư mục gốc** (`vercel.json`, `netlify.toml`, `firebase.json`, `.vercelignore`) lẫn **bên trong thư mục `web/`** (`web/vercel.json`, `web/netlify.toml`), nên bạn có thể deploy nguyên repo GitHub hoặc chỉ riêng thư mục `web/` mà không cần chỉnh tay cấu hình.

### Các tối ưu đã tích hợp sẵn
- **Cache đa tầng cho PWA**: `index.html` luôn kiểm tra bản mới (`max-age=0, must-revalidate`), `sw.js` tắt cache hoàn toàn (`no-cache, no-store`), `web-config.js` / `web-platform.js` dùng `stale-while-revalidate`, còn thư mục `icons/` cache 1 năm (`immutable`).
- **Tương thích tuyệt đối với đăng nhập Google & Google Drive**: đặt `Cross-Origin-Opener-Policy: same-origin-allow-popups` kèm proxy `/__/auth/*` về Firebase Auth và bộ header bảo mật (`HSTS`, `nosniff`, `SAMEORIGIN`, `Permissions-Policy`).
- **Giữ nguyên đường dẫn Service Worker**: tắt post-processing viết lại URL của Netlify (`skip_processing = true`) và loại trừ tệp Android khỏi bản upload Vercel qua `.vercelignore`.

---

## Cách 1: Vercel (1 chạm từ GitHub hoặc CLI)

- **Từ GitHub**: Vào [vercel.com](https://vercel.com) → **Add New Project** → chọn repo → nhấn **Deploy** luôn (file `vercel.json` ở gốc đã tự trỏ `outputDirectory = "web"` và bỏ qua phần Android).
- **Từ máy tính (CLI)**: Chạy `npx vercel --prod` tại thư mục gốc hoặc bên trong `web/`.

---

## Cách 2: Netlify (Kéo-thả hoặc GitHub)

- **Kéo-thả nhanh**: Vào [app.netlify.com/drop](https://app.netlify.com/drop) → kéo-thả nguyên thư mục `web/`.
- **Từ GitHub**: Vào [app.netlify.com](https://app.netlify.com) → **Import from Git** → chọn repo → nhấn **Deploy** (file `netlify.toml` ở gốc đã tự đặt `publish = "web"`).

---

## Cách 3: Firebase Hosting (Dùng sẵn tên miền Google Auth)

```bash
npm install -g firebase-tools
firebase login
firebase use gen-lang-client-0687041618
firebase deploy --only hosting
```

---

## Bắt buộc khi dùng tên miền Vercel / Netlify / tên miền riêng

Để nút **Đăng nhập Google** và **Kết nối Google Drive 1 chạm** hoạt động trên tên miền mới:
1. **Firebase Console** → **Authentication** → **Settings** → **Authorized domains** → thêm tên miền mới (ví dụ `ten-du-an.vercel.app` hoặc `ten-du-an.netlify.app`).
2. **Google Cloud Console** → **APIs & Services** → **Credentials** → mở OAuth 2.0 Web Client ID (`1098390953607-c8r17ifp3oss9tgjanqeu8jqhe5brhku.apps.googleusercontent.com`) → thêm `https://<ten-mien-cua-ban>` vào **Authorized JavaScript origins**.
