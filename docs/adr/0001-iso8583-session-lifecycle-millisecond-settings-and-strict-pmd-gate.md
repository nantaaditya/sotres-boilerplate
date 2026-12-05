# ADR-0001: Siklus sesi ISO8583 (reconnect, sign-on, echo), konfigurasi waktu dalam milidetik, dan PMD gate tanpa baseline

| Field | Isi |
|-------|-----|
| **Status** | Proposed (2026-12-05), menunggu push, pull request, dan review |
| **Deciders** | diisi saat review |
| **Technical story** | Tanpa tiket (tautan Jira diisi saat review) |
| **Service** | `sotres` (So-T-Res, ISO 8583 to REST API) |
| **Branch** | `chore/pmd-gate` terhadap `origin/master` |
| **Cakupan diff** | 24 commit, 91 file, +2447/−426 (tanpa commit ADR ini), tanpa migrasi database |

---

## Context

Koneksi ke ISO server belum punya siklus sesi yang pasti: kegagalan koneksi pertama merusak startup, sign-on tidak dijamin terjadi setelah reconnect, dan transaksi tetap diproses tanpa sesi yang disetujui. Selain itu, satuan konfigurasi waktu tidak seragam dan kualitas kode belum dijaga oleh build.

| Tiket | Masalah di `origin/master` | Akibat |
|-------|---------------------------|--------|
| - | Koneksi pertama yang gagal melempar exception, sementara Netty tetap mencoba reconnect | Proses tertinggal dengan Tomcat dan database tertutup, tetapi host melihat koneksi hidup |
| - | Sign-on tidak diulang sampai disetujui, dan status sign-off tidak menahan transaksi | Aplikasi dapat bekerja tanpa sesi yang sah |
| - | Message tanpa DE48 berformat TLV gagal saat pembentukan selector | Balasan sign-on tidak pernah diproses |
| - | Timer idle tidak pernah terpasang, dan sebagian env waktu memakai detik | Konfigurasi menyesatkan, dan tidak ada keepalive saat scheduled echo mati |
| - | Tidak ada static analysis gate | Pelanggaran baru tidak menggagalkan build |

**Lingkungan:** Java 25, Spring Boot 4.1.1, servlet MVC dengan virtual threads, transport jReactive-8583 1.5.1 di atas Netty, PostgreSQL. Event loop Netty tidak boleh diblok.

### Fitur dan service yang terdampak

| Fitur | Class utama | Layanan eksternal yang disentuh |
|-------|-------------|----------------------------------|
| Koneksi dan startup | `CoreConfiguration`, `ConnectionMonitor`, `EnhancedIsoClient` | ISO server |
| Sesi jaringan | `SignOnManager`, `EchoTracker`, `NetworkService`, `NetworkProcessorParticipant` | ISO server |
| Transaksi inbound dan outbound | `TransactionProcessorParticipant`, `EnhancedIsoClient` | ISO server, downstream REST |
| Konfigurasi waktu | `IsoMessageNetworkConfiguration`, `AsyncTaskConfiguration`, `CaffeineCacheHelper` | - |
| Kualitas build | `pom.xml`, `config/pmd/ruleset-gate.xml`, `BaseClient` | - |

---

## Decision

Sebelas keputusan diambil. Istilah status sesi: **Signed On** berarti sesi disetujui, **Not Signed On** berarti belum disetujui dan dipulihkan otomatis, **Signed Off** berarti sengaja ditahan sampai ada sign-on. Alasan dan alternatif ada di bagian *Options Considered*.

| # | Tiket | Keputusan | Ringkasan |
|---|-------|-----------|-----------|
| **D1** | - | Aplikasi tetap start saat ISO server tidak terjangkau | Percobaan pertama ditunggu tetapi tidak wajib berhasil; reconnect diserahkan ke library setiap `RECONNECT_INTERVAL`, tiap percobaan dicatat `ConnectionMonitor` |
| **D2** | - | Sign-on dikirim setelah setiap koneksi terbentuk dan diulang sampai disetujui | `SignOnManager`, `AUTO_SIGN_ON_ENABLED`, `SIGN_ON_RETRY_INTERVAL`; penolakan dicatat WARN beserta DE39. Sign-on yang diminta saat sudah Signed On dikirim sekali, dan penolakannya tidak menggugurkan sesi |
| **D3** | - | Sign-off menahan message tanpa memutus TCP | Hanya sign-on manual atau request sign-on dari host yang membukanya, juga setelah reconnect; status tidak disimpan melewati restart |
| **D4** | - | Transaksi ditolak selama belum sign-on | Request inbound dibalas DE39 `91`, kirim outbound ditolak; response atas request sebelumnya dan message `08xx` tetap lewat |
| **D5** | - | Balasan sign-on dicocokkan dengan STAN (DE11) | Hanya balasan untuk percobaan yang belum dijawab yang dihitung, maksimal 20 STAN terakhir |
| **D6** | - | Setiap echo ditunggu balasannya | Setelah `ECHO_MAX_FAILURE` kegagalan beruntun, sesi menjadi Not Signed On dan sign-on diulang |
| **D7** | - | Aplikasi memasang timer idle sendiri | `IdleStateHandler` dalam milidetik (`NETWORK_IDLE_TIMEOUT`), mengirim echo `0800` DE70 `301` |
| **D8** | - | Semua env waktu dalam milidetik | Lima env `*_SECONDS` berganti nama; `TIME_OUT_SECOND` menjadi `NETWORK_TIME_OUT` dan nama lama tetap dibaca |
| **D9** | - | PMD gate di `mvn verify` tanpa baseline | Ruleset `config/pmd/ruleset-gate.xml`; `createRestSender` menjadi `final`, `IsoCallbackConstant.MTIs` menjadi `MTIS` |
| **D10** | - | Satu instance per ISO server | Status sesi disimpan di memori; ISO server menganggap koneksi lama tidak valid saat ada koneksi baru |
| **D11** | - | Detail health `healthy` dihapus | `UP`/`DOWN` dan `connected` mengikuti koneksi TCP, `signOn` mengikuti sesi |

Perbaikan pendukung tanpa pilihan desain: message dengan DE48 kosong atau bukan TLV tidak lagi dibuang; handler error tetap bekerja saat exception tanpa message; nilai `SIGN_ON_RETRY_INTERVAL`, `ECHO_MAX_FAILURE`, dan `NETWORK_IDLE_TIMEOUT` yang tidak positif menggagalkan startup; kegagalan menyimpan dead letter dicatat beserta `requestId`.

---

## Options Considered

| # | Pilihan | Status | Alasan |
|---|---------|--------|--------|
| **D1** | Tetap hidup dan biarkan library reconnect | **Dipilih** | Sesuai rencana auto-retry koneksi ke host |
| | Fail fast: matikan client, proses keluar | Ditolak | Retry menjadi bergantung pada restart oleh orchestrator |
| | Mekanisme retry buatan sendiri | Ditolak | Library sudah melakukan retry; lapisan tambahan berisiko membuat koneksi ganda |
| **D2** | Retry sampai disetujui | **Dipilih** | Penolakan sementara dari host tidak menghentikan upaya sign-on |
| | Retry hanya sampai ada balasan apa pun | Ditolak | Satu penolakan membuat aplikasi tidak pernah sign-on tanpa tindakan manual |
| | Penolakan saat sudah Signed On menggugurkan sesi | Ditolak | Satu permintaan manual dapat menghentikan semua transaksi; sesi yang mati sudah dideteksi echo |
| **D3** | TCP tetap terbuka, message tidak diteruskan | **Dipilih** | Keputusan atas perilaku sign-off dari kedua arah |
| | Putuskan koneksi TCP saat sign-off | Ditolak | Diputuskan koneksi tetap tersambung |
| | Simpan status sign-off melewati restart | Ditolak | Diputuskan tidak diperlukan |
| **D4** | Tolak semua request transaksi, termasuk reversal dan advice | **Dipilih** | ISO server akan mengirim ulang |
| | Loloskan reversal dan advice | Ditolak | Tidak diperlukan karena ada retry dari ISO server |
| **D5** | Simpan semua STAN yang belum dijawab | **Dipilih** | Balasan terlambat tidak membatalkan sesi yang sudah disetujui |
| | Cocokkan hanya STAN terakhir | Ditolak | Host yang selalu lebih lambat dari interval retry tidak akan pernah disetujui |
| | Terima balasan tanpa pencocokan | Ditolak | Penolakan terlambat membuat aplikasi signed off setelah retry berhenti, sehingga semua transaksi ditolak |
| **D6** | Lacak balasan echo dan sign-on ulang setelah N kegagalan | **Dipilih** | Sesi yang tidak merespons terdeteksi dan dipulihkan |
| | Alternatif belum didokumentasikan, diisi saat review | - | - |
| **D7** | Timer sendiri dan echo `0800` milik aplikasi | **Dipilih** | Format sama dengan message jaringan lain, dan tidak bergantung pada echo listener library |
| | Aktifkan timer bawaan library | Ditolak | Hanya terpasang bersama echo listener library, dengan heartbeat `0804` tanpa DE70 |
| | Pakai `network.time-out` sebagai idle timeout | Ditolak | Waktu tunggu balasan dan masa hening berbeda, dan idle perlu lebih besar dari `ECHO_INTERVAL` |
| **D8** | Nama baru tanpa fallback untuk env `*_SECONDS` | **Dipilih** | Nilai lama dalam detik tidak mungkin terbaca sebagai milidetik |
| | Fallback ke nama lama | Ditolak | Angka detik akan ditafsirkan sebagai milidetik; fallback hanya aman untuk `TIME_OUT_SECOND` yang memang milidetik |
| **D9** | Gate penuh setelah semua pelanggaran dibereskan | **Dipilih** | Setiap pelanggaran rule gate menggagalkan build |
| | Pertahankan baseline | Ditolak | Dipakai sebagai tahap awal; pelanggaran baru dari rule yang sudah terdaftar pada class yang sama lolos |
| | Masukkan `AvoidCatchingGenericException` ke gate | Ditolak | Hanya dijadikan sinyal review |
| **D10** | Satu instance per ISO server | **Dipilih** | Pembatalan koneksi lama ditangani ISO server, dan sign-off dilakukan sebelum rolling deployment |
| | Beberapa instance untuk satu ISO server | Ditolak | Tidak diperbolehkan |
| **D11** | Hapus `healthy` | **Dipilih** | Nilainya bergantung pada urutan kejadian, bukan status; `connected` dan `signOn` sudah cukup |
| | Ubah `UP`/`DOWN` mengikuti sign-on | Ditolak | Aplikasi adalah ISO8583 client: TCP dapat tersambung sebelum sign-on dimulai |

---

## Consequences

### Positive

| # | Dampak positif | Keputusan terkait |
|---|----------------|--------------------|
| P1 | ISO server yang mati saat deploy tidak lagi merusak startup | D1 |
| P2 | Sesi pulih sendiri setelah koneksi putus, penolakan sementara, atau echo yang gagal | D2, D6 |
| P3 | Transaksi tidak diproses di luar sesi yang disetujui | D3, D4 |
| P4 | Balasan terlambat atau dari koneksi lama tidak mengubah status sesi | D5 |
| P5 | Koneksi hening tetap mendapat lalu lintas walaupun scheduled echo dimatikan | D7 |
| P6 | Satu satuan untuk semua env waktu | D8 |
| P7 | Kualitas kode dijaga otomatis oleh build | D9 |

### Negative

| # | Dampak negatif | Keputusan terkait |
|---|----------------|--------------------|
| N1 | `/actuator/health` tetap `UP` saat Not Signed On maupun Signed Off karena status mengikuti koneksi TCP; sesi hanya terlihat di detail `signOn`, yang tidak membedakan keduanya | D1, D3, D4 |
| N2 | Reversal dan advice ikut ditolak selama belum sign-on, sehingga penyelesaiannya menunggu retry dari ISO server | D4 |
| N3 | Host yang tidak mengembalikan DE11 yang sama tidak akan pernah dianggap menyetujui sign-on | D5 |
| N4 | Setelah restart, status sign-off hilang dan sign-on otomatis berjalan lagi | D3 |
| N5 | Lima env lama diabaikan tanpa peringatan, dan kunci YAML lama tidak lagi dikenali | D8 |
| N6 | Subclass yang meng-override `createRestSender` atau memakai `MTIs` tidak bisa dikompilasi | D9 |
| N7 | Monitoring yang membaca detail `healthy` kehilangan field tersebut | D11 |
| N8 | Tidak ada instance cadangan untuk satu ISO server | D10 |
| N9 | Selama rolling deployment, transaksi dibalas DE39 `91` sejak pod lama Signed Off sampai pod baru Signed On | D3, D4, D10 |

Sebagian penyelesaian D9 (memecah satu `catch` menjadi dua dan satu suppress) hanya memenuhi aturan PMD tanpa mengubah perilaku.

Untuk N1 sudah dipertimbangkan status `DOWN` saat belum sign-on (instance berisiko dikeluarkan load balancer atau di-restart liveness probe) dan health group terpisah untuk sesi ISO. Perilaku saat ini diputuskan tetap.

### Risks yang diterima sadar

| Risiko | Alasan diterima |
|--------|-----------------|
| `GET /internal-api/network/sign-off` tanpa autentikasi dapat menghentikan semua transaksi | Diatur lewat SOP untuk saat ini |
| Selama rolling deployment, pod lama yang Signed Off masih memegang TCP dan akan reconnect jika diputus | Server diasumsikan baru memindahkan koneksi saat pod baru Signed On, sedangkan pod yang Signed Off tidak mengirim sign-on |
| Balasan echo idle tidak dilacak, sehingga tanpa scheduled echo kegagalan sesi tidak terdeteksi | Pelacakan kegagalan ditangani scheduled echo yang aktif secara default |
| Echo idle tetap terkirim saat sign-off manual | Message `08xx` memang tidak ditahan oleh sign-off |

### Perubahan konfigurasi dan skema

| Item | Nilai | Catatan |
|------|-------|---------|
| `AUTO_SIGN_ON_ENABLED` | `true` | Baru |
| `SIGN_ON_RETRY_INTERVAL` | `15000` | Baru, harus di atas 0 |
| `ECHO_MAX_FAILURE` | `3` | Baru, harus di atas 0 |
| `NETWORK_IDLE_TIMEOUT` | `60000` | Baru, harus di atas 0 |
| `NETWORK_TIME_OUT` | `15000` | Pengganti `TIME_OUT_SECOND`, nama lama masih dibaca |
| `ASYNC_KEEP_ALIVE` | `30000` | Pengganti `ASYNC_KEEP_ALIVE_SECONDS` |
| `TRANSACTION_KEEP_ALIVE` | `60000` | Pengganti `TRANSACTION_KEEP_ALIVE_SECONDS` |
| `TRANSACTION_RESPONSE_KEEP_ALIVE` | `60000` | Pengganti `TRANSACTION_RESPONSE_KEEP_ALIVE_SECONDS` |
| `CONTEXT_CACHE_TTL` | `60000` | Pengganti `CONTEXT_CACHE_TTL_SECONDS` |
| `ADDITIONAL_CONTEXT_CACHE_TTL` | `60000` | Pengganti `ADDITIONAL_CONTEXT_CACHE_TTL_SECONDS` |
| `keep-alive-millis`, `expire-after-write-millis` | - | Kunci YAML pengganti versi `-seconds` |

### Alur rolling deployment

| Langkah | Kejadian | Status pod lama | Status pod baru |
|---------|----------|-----------------|-----------------|
| 1 | Server mengirim sign-off ke pod lama | Signed Off, TCP masih dipegang | belum ada |
| 2 | Pod baru dinyalakan sampai sign-on disetujui; server memindahkan koneksi ke pod baru | Signed Off | Signed On |
| 3 | Pod lama dimatikan | mati | Signed On |

Jika pod baru gagal Signed On, pod lama tetap Signed Off sampai ada sign-on manual atau dari server.

### Tindakan sebelum deploy

| # | Tindakan | Pemilik | Alasan |
|---|----------|---------|--------|
| 1 | Ganti nama dan satuan lima env `*_SECONDS` di semua environment | Ops | Nilai lama diabaikan dan default dipakai |
| 2 | Perbarui kunci YAML milik sendiri ke versi `-millis` | Dev | Kunci lama membuat cache tanpa TTL dan keep-alive 0 |
| 3 | Periksa turunan project yang meng-override `createRestSender` atau memakai `MTIs` | Dev | Breaking change saat kompilasi |
| 4 | Pasang alarm pada detail `signOn` dari `/actuator/health` | Ops | Status `UP` tidak menandakan transaksi diterima |
| 5 | Tetapkan SOP pemakaian `/internal-api/network/**` | Ops | Endpoint sign-off belum berautentikasi |
| 6 | Ikuti alur rolling deployment di bawah, dengan satu pod aktif di luar masa pergantian | Ops | D10 |
| 7 | Hapus pemakaian detail `healthy` pada monitoring | Ops | D11 |

---

## Review Date

| Item | Isi |
|------|-----|
| **Tinjau ulang** | 2027-03-05 (usulan) |
| **Pemicu tinjau lebih awal** | Lonjakan DE39 `91`; log `sign on declined` atau `ignoring sign on response` berulang; transaksi gagal sementara health `UP`; host mengeluhkan echo saat sign-off |
| **Pertanyaan terbuka** | Apakah host memang baru memindahkan koneksi saat pod baru Signed On, bukan saat TCP baru terbuka? Bolehkah echo idle dikirim saat sign-off? Kapan endpoint internal diberi autentikasi? |

Di luar keputusan ini masih terbuka: kegagalan memuat konfigurasi saat startup hanya dicatat di log (`SystemPropertiesServiceImpl`), dan entri `retryable-exceptions` yang salah format dilewati tanpa peringatan (`RetryConfiguration`).

---

## Referensi

| Dokumen | Path |
|---------|------|
| Panduan developer | `docs/DEVELOPER_GUIDE.md` |
| Environment variables | `docs/ENVIRONMENT_VARIABLES.md` |
| API reference | `docs/API_REFERENCE.md` |
| Diagram sesi jaringan | `.diagram/sotres_network.puml` |
| PMD ruleset gate | `config/pmd/ruleset-gate.xml` |
| PMD ruleset report | `config/pmd/ruleset-report.xml` |

Verifikasi: `mvn clean verify` pada 2026-12-05 menjalankan 621 test tanpa kegagalan, dengan coverage dan PMD gate terpenuhi.
