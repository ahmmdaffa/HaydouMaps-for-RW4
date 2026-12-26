# HaydouMaps for Redmi Watch 4

Aplikasi navigasi **Google Maps Turn-by-Turn + Peta Jalur Live** yang dirancang khusus untuk **Redmi Watch 4** (`lchz.watch.n65gl`, layar kotak AMOLED `390×450`, Xiaomi HyperOS / Vela) dan HP Android (non-root).

## Fitur Target
- **Peta Jalan Live + Garis Rute (OSRM / OpenStreetMap)** + **Ikon Panah Belokan, Jarak, Nama Jalan, dan ETA** dari Google Maps.
- **2 Mode Tampilan:** `PETA + PANAH` dan `PANAH BESAR` (mudah dibaca sekilas saat naik motor & mobil).
- **Tema Malam (Gelap — default) & Siang (Terang kontras tinggi)**.
- **Tanpa Getar & Tanpa Suara** (`SENYAP`) + **Keep Screen On (`AWAKE`)** agar layar tidak padam saat berkendara.
- **Koneksi Bluetooth Langsung (`Classic Bluetooth SPP V1` → `@system.interconnect`)** — tanpa server cloud, tanpa Notify PRO, tanpa Root HP.

## Status Pengembangan

### Tahap 1 — Proof of Concept (`watch-poc/`) ✅ Selesai & Terverifikasi di Perangkat Asli
Diuji langsung di **Redmi Watch 4 (`lchz.watch.n65gl`, firmware `2.2.83`)** dengan hasil:
- Pemasangan `.rpk` sukses via **Classic Bluetooth SPP V1** (memerlukan ruang penyimpanan watchface yang cukup agar tidak terkena `status=3` / low storage).
- `@system.fetch` & `@system.request` tidak tersedia di firmware Redmi Watch 4 → digantikan dengan **`@system.interconnect`** (`send`, `onmessage`, `onopen`, `onclose`, `onerror`) yang terverifikasi aktif.
- `<canvas>` tidak tersedia di firmware Redmi Watch 4 → rendering peta live menggunakan **`@system.file` (`file.writeArrayBuffer`) → `<image>`**, terverifikasi menampilkan peta JPEG tajam di layar `390×450`.
- `@system.brightness` (`setKeepScreenOn`) terverifikasi aktif (`AWAKE: ON`).

### Tahap 2 — Production App *(Sedang Dibangun)*
- `watch-app/` — Aplikasi jam **HaydouMaps** (`HaydouMaps.rpk`) dengan tata letak simetris mengikuti kelengkungan bezel `390×450` & ikon bulat `96×96`.
- `android-bridge/` — Aplikasi pendamping **HaydouMaps Bridge** (`HaydouMapsBridge.apk`, Pure Java Android minimalis) untuk menyadap notifikasi Google Maps, melacak GPS, merender peta OSRM/OSM, dan mengirimnya langsung via SPP V1 ke Redmi Watch 4.
