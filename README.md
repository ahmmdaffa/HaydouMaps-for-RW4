# HaydouMaps for Redmi Watch 4

Aplikasi navigasi **Google Maps Turn-by-Turn + Peta Jalur Live** khusus untuk **Redmi Watch 4** (`lchz.watch.n65gl`, layar kotak AMOLED `390×450`, Xiaomi HyperOS / Vela) dan HP Android (non-root).

## Fitur Utama
- **Peta Jalan Live + Garis Rute (OSRM & OpenStreetMap)** lengkap dengan **ikon panah belokan, jarak, nama jalan, dan ETA** dari Google Maps (Bahasa Indonesia & Inggris).
- **2 Mode Tampilan di Jam:** **`PETA + PANAH`** dan **`PANAH BESAR`** (1-tap untuk ganti tampilan saat berkendara motor/mobil).
- **Tema Malam (Gelap — default) & Siang (Terang kontras tinggi)** yang tersinkronisasi antara jam dan HP.
- **Tanpa Getar & Tanpa Suara** (`SENYAP`) + **Keep Screen On (`ON`)** agar layar jam tetap menyala saat berkendara.
- **Koneksi Bluetooth Langsung (`Classic Bluetooth SPP V1` → `@system.interconnect`):** tanpa Notify for Xiaomi, tanpa server cloud, tanpa API key berbayar, tanpa Root HP.

---

## Struktur Proyek
- `watch-poc/` — Hasil uji coba **Tahap 1 (PoC)** yang memverifikasi instalasi `.rpk`, `@system.interconnect`, `@system.file` (`writeArrayBuffer` → JPEG `<image>`), dan `@system.brightness` (`setKeepScreenOn`) langsung di Redmi Watch 4 firmware `2.2.83`.
- `watch-app/` — Aplikasi jam **HaydouMaps** (`HaydouMaps.rpk`) khusus layar kotak `390×450` dengan margin rapi mengikuti kelengkungan bezel & ikon bulat `96×96`.
- `android-bridge/` — Aplikasi pendamping **HaydouMaps Bridge** (`HaydouMapsBridge.apk`, Pure Java Android minimalis) untuk menyadap notifikasi Google Maps, melacak GPS, menghitung rute OSRM, merender peta OSM, dan mengirimnya langsung lewat Bluetooth SPP V1 ke Redmi Watch 4.

---

## Cara Build

### 1. Build Aplikasi Jam (`HaydouMaps.rpk`)
```powershell
cd watch-app
npm install
npx aiot build
```
Output: `watch-app/dist/com.haydou.maps.debug.1.0.0.rpk` (atau `HaydouMaps.rpk`).

### 2. Build Aplikasi HP (`HaydouMapsBridge.apk`)
Membutuhkan JDK 21 + Android SDK Command-Line Tools (`platforms;android-35` & `build-tools;35.0.0`, tanpa Android Studio):
```powershell
cd android-bridge
.\build.ps1
```
Output: `android-bridge/dist/HaydouMapsBridge.apk`.

---

## Cara Pasang & Pakai
1. **Pasang `HaydouMaps.rpk` ke Redmi Watch 4** (cukup sekali saat install/update):
   - Via **Gadgetbridge** → kartu Redmi Watch 4 → `⋮` → **File Installer** → pilih `HaydouMaps.rpk` → **Install**.
   - *(Pastikan sisa slot memori watchface lega agar tidak terkena `status=3`.)*
2. **Pasang `HaydouMapsBridge.apk` di HP Android**:
   - Matikan screen mirroring sementara jika aktif, lalu install `HaydouMapsBridge.apk` dari File Manager HP.
3. **Konfigurasi Sekali di `HaydouMaps Bridge`:**
   - Pilih **`Redmi Watch 4`** pada daftar perangkat Bluetooth paired.
   - Masukkan **Auth Key** 32 karakter hex milik jam kamu *(tersimpan lokal di HP saja, tidak pernah dikirim ke internet)*.
   - Berikan izin **Notifikasi Google Maps**, **Bluetooth & Lokasi GPS**, dan atur **Baterai Tidak Dibatasi**.
4. **Penggunaan Saat Berkendara:**
   - Jeda sementara **Mi Fitness / Gadgetbridge** agar Bluetooth tidak rebutan.
   - Buka **HaydouMaps Bridge** → tekan **`SAMBUNGKAN JAM`** (aplikasi `HaydouMaps` otomatis terbuka di Redmi Watch 4!).
   - Ketik tujuan lalu tekan **`MULAI PETA + GOOGLE MAPS`** *(atau Share tujuan dari Google Maps → HaydouMaps Bridge, atau tekan **`TES DEMO KE JAM`** untuk simulasi di rumah)*.
   - Setelah sampai tujuan, tekan **`PUTUSKAN`** di HaydouMaps Bridge → nyalakan lagi **Mi Fitness** seperti biasa.
