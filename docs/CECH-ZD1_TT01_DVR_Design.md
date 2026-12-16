# CECH-ZD1J × DOCOMO TT01 自宅DVR 設計書 v1.6

- Status: 実装反映版（2026-12-13）
- Date: 2026-12-13
- 対象: Sony CECH-ZD1J（torne USB地デジチューナー） + DOCOMO TT01（Android TV 8.0）
- 前提: 個人利用・再配布なし・LAN/VPN内
- 実測記録: `docs/PROGRESS.md`
- レビュー: `docs/REVIEW_2026-12-13.md`
- 詳細設計: `docs/RECORDING_PIPELINE.md`
- 受入試験: `docs/TEST_PLAN.md`
- 運用: `docs/OPERATIONS.md`
- 決定記録: `docs/ADR.md`
- 旧版: v1.0〜v1.5を本v1.6が置き換える

### 変更履歴

| 版 | 日付 | 主な変更 |
|---|---|---|
| v1.0 | 2026-12-12 | A1〜A6を反映。録画専用・MP4・ムーブ1回・ローカル優先。 |
| v1.1 | 2026-12-13 | レビュー反映。PWA/API同一オリジン、Firebase MVP外、TLS終端の現実案、ムーブ2段階確認、A5保持量修正、Media3 TsExtractor、720p30、Gate 1 Go/No-Go。 |
| v1.2 | 2026-12-13 | 認証をWebAuthnパスキーから**ローカルパスワード + HttpOnlyセッション**へ変更。TLSは**TT01のローカルCA証明書**を既定に。TailscaleアプリはVPN/MagicDNSのみ。パスキー不要のため公開信頼certは必須ではない。 |
| v1.3 | 2026-12-13 | `bench-app`実測。デコード単体2.4x、実時間720p30 0.93x/18fps、**Surface入力エンコーダ20.4fps**。ByteBuffer入力パイプラインを次の候補に。 |
| v1.4 | 2026-12-13 | 追試。ByteBufferチューニングは67.3fpsで改善なし。`glReadPixels`/ImageReaderハイブリッドも720p/540pで1.2x未達。**TT01単体720p30/1.2xはNo-Go**。最良はByteBuffer1.12x。mini PCまたは1.12x受容の判断へ。 |
| v1.5 | 2026-12-13 | **バッチ方式を採用**。5分TSチャンクのリング（最大2GB）、逐次/夜間変換、MP4検証後にTS削除。1番組60分まで。TT01内蔵のみ。1.2xは必須にしない。 |
| v1.6 | 2026-12-13 | EIT（番組表）取得とPWAの番組表・EPG予約を実装。A6を「録画開始/停止とチャンネルスキャンはTT01本体、予約はPWA可」に改訂。EPGはクリア送出のためB-CAS不要。 |

---

## 0. 決定事項

| ID | 決定 |
|---|---|
| A1 | チャンネルスキャンを実装し、管理メニューからチャンネル／サービスを自分で選べるようにする。 |
| A2 | **リアルタイム視聴は実装しない。** ライブ、追っかけ、HLSライブ配信は対象外。視聴は録画済みMP4のみ。利用者は本人1人。 |
| A3 | ダウンロードは**ムーブ1回**。ダウンロード後にユーザーが保存を確認した時点でTT01側をムーブ扱いにし、再ダウンロード不可。失敗・中断は再試行可。 |
| A4 | **ローカル優先（A案）**。動画はTT01に保存し、VPN経由でダウンロード。FirebaseはMVPでは使わない（無料・同一オリジン・ローカル認証のため）。 |
| A5 | ローカル保持は**2日**、**1日2時間以下**、**最大4時間/約5.4GB**、**6GBソフトリミット**。**TSは一時チャンク（最大2GB/約20分のリング）として保存し、MP4検証後に削除**。録画/変換中はTSリング2GB+空き1GBを確保するため、古いMP4を優先削除する。1番組は**60分まで**。ムーブ確認済みは即時〜猶予後に削除。超過時は古い未ダウンロードから削除。 |
| A6 | **録画の実行とチャンネルスキャンはTT01本体**。WebUIには録画の開始／停止、チャンネルスキャンを実装しない。一方、**予約の作成・取消はPWAの番組表から行える**。WebUIは予約状況、録画一覧、再生、ダウンロードも提供する。キーワード自動予約と番組延長追従は引き続きMVP外。 |
| 将来 | 番組表（EPG）から番組名・説明をAIへ渡し、おすすめを表示して録画できる拡張を想定する。MVPでは実装しない。 |

### 0.1 A5 / A6の解釈

A5の「2日」「2時間以下（ダウンロードしたものの中から）」は、次のように解釈する。

- ローカル保持は**2日**。
- 1日あたりの録画量の目安は**2時間以下**。
- 最大保持は**4時間分（2日×2時間、720p/3Mbpsで約5.4GB）**。
- ソフトリミットは**6GB**（約4.4時間）。9GB空きのうち、Android用に約1〜2GBを残す。
- **TSは一時チャンク（5分単位、最大2GB/約20分のリング）**として保存し、MP4の検証後に削除する。TSは保持量の6GBには含めないが、**TSリング2GB + 空き下限1GB**を確保するため、録画/変換中は古いMP4を削除して6GBソフトリミットより低い運用になることがある。
- **1番組は60分まで**。60分を超える番組はTSリング/MP4の容量が不足するため、MVPでは録画しない（外部ストレージ対応は将来）。
- ムーブ確認済みは即時〜猶予後に削除する。
- 未ダウンロードの録画が上限を超えた場合、古い順に自動削除し、メールで通知する。
- 「合計2時間」が正しい場合は、この解釈だけを戻せばよい。

A6は次のように解釈する。

- 録画の実行（今すぐ録画）とチャンネルスキャンはTT01本体の管理メニューで行う。
- PWAは、番組表（EPG）、予約の作成・取消、予約状況、録画一覧、再生、ダウンロード、チャプター編集を提供する。
- PWAから録画開始／停止とチャンネルスキャンはできない。
- キーワード自動予約、番組延長追従、AI推薦はMVP外。
- 予約の変更（時刻・時間の編集）は行わず、取消して作り直す。

### 0.2 追加の設計決定（v1.2）

| ID | 決定 | 理由 |
|---|---|---|
| D1 | PWAとAPIは**同一オリジン**で配信する。 | Cookieセッションを同一オリジンで安全に使うため。 |
| D2 | Firebase Hosting/Auth/Firestore/Storageは**MVPでは使わない**。 | 同一オリジン・ローカル認証・無料・単一の真実源のため。 |
| D3 | TLSは**TT01のローカルCA証明書**を既定。ヘルパー/独自ドメインCaddyは代替。 | TailscaleアプリはVPNのみでTLS終端しないため。パスキーをやめたので公開信頼certは必須ではない。 |
| D4 | 認証は**ローカルパスワード + HttpOnlyセッション**。 | 本人1人。通常の認証で十分。端末/ブラウザ依存を減らす。 |
| D5 | ムーブは**ユーザー確認の2段階**。 | 送信完了≠保存完了。iOSのダウンロード完了を検知できないため。 |
| D6 | TS demuxは**Media3 TsExtractor**を第一候補。 | 自作パーサのリスクを避け、ライブTSの実績を使う。 |
| D7 | 出力は**720p30 / 3Mbps**を第一候補。 | エンコード負荷と容量を抑える。720p60は性能次第。 |
| D8 | **Gate 1の性能試験をPhase 1の最初**に置く。 | デコード単体が約0.97xで、実時間性が未証明のため。 |

---

## 1. 目的 / 非目的

### 目的

- CECH-ZD1Jで地デジを手動予約録画する。
- 録画はTT01本体で実行し、MP4として保存する。
- iPhone / WindowsのPWAから、予約状況・録画一覧を確認する。
- iPhone / WindowsへMP4をダウンロードする。ダウンロードはムーブ1回（ユーザー確認ベース）。
- 録画は720p / H.264 / 3Mbps。**バッチ方式**で処理する（TSチャンク→夜間/逐次変換）。1番組60分まで。
- TSは一時チャンクのみ保存し、MP4検証後に削除する。MP4のみ永続保存する。
- CMは除去しない。チャプターは手動（MVP）。
- VPN（Tailscale等）経由でTT01へ接続する。
- パスワードで本人のみ利用する。
- 録画完了・失敗・容量不足・熱をメール通知する。
- ログ、ヘルスチェック、バックアップを持つ。

### 非目的

- リアルタイム視聴、ライブ視聴、追っかけ再生。
- HLS、ABR、低遅延配信。
- EPG、番組表、キーワード自動予約、番組延長追従（MVP外）。
- BS/CS、4K、複数チューナー、複数同時録画。
- 家族アカウント、共有リンク、不特定多数への配信。
- CMカット、CM除去。
- 字幕、多重音声、データ放送。
- iOSネイティブアプリ。
- DTCP-IP準拠、DRM回避。
- Firebase Storageへの動画保存。
- Firebase Hosting/Auth/FirestoreのMVP利用。
- WebAuthn/パスキー認証（MVPでは使わない）。
- TOTP/2段階認証（MVPでは必須としない。将来オプション）。

---

## 2. 確定済みの実機環境

| 項目 | 内容 |
|---|---|
| チューナー | Sony CECH-ZD1J（ISDB-T専用、1チューナー、USB `054c:04b2`） |
| B-CAS | 赤カード。チューナー内蔵スロット。 |
| サーバー | DOCOMO TT01（Android TV 8.0、Hi3798C V200、4コア1.6GHz / 実機1.2GHz上限、RAM 2.81GB、ROM 16GB） |
| 空き容量 | `/data` 11.82GB中、空き9.0〜9.2GB |
| root | なし（`su: not found` / Permission denied） |
| ABI | `armeabi-v7a`（32bit） |
| USB | 2ポート。外部USBストレージは読み取り専用/未マウント。TS保存には使わない。 |
| ネットワーク | Wi-Fi `192.168.0.250`。24時間運用は有線LAN推奨。 |
| クライアント | iPhone（PWA）、Windows（PWA） |
| 対象外端末 | Xperia 601SO（`CB512CL8KM`）。ADB/インストール対象にしない。 |
| 利用者 | 本人1人 |
| チューナー優先度 | 予約録画 > チャンネルスキャン。ライブなし。 |
| 画質 | 720p / H.264 / 3Mbps / AAC。1時間約1.35GB。 |
| 変換時間 | 1時間番組を1時間以内（Gate 1の合格条件。未証明）。 |
| CM | 除去しない。チャプターは手動（MVP）。 |

### 2.1 Gate 0の実測結果（要約）

| 項目 | 結果 |
|---|---|
| USB認識 / 権限 / open / claim | PASS |
| `coaxd 0.1.5` のAndroid実行 | PASS |
| USB fd handover | PASS（`{"ok":true,"location":"android:054c:04b2"}`） |
| チューナー open/probe | PASS |
| ch21 / ch22 ロック | PASS（ch21 521.142857MHz、ch22 527.142857MHz） |
| ch27 | この環境ではロックせず |
| 5秒TS取得 | 10,972,996 bytes |
| B-CASカード | `present=true` |
| B-CAS APDU | ATR取得、`90 30 00 00 00` → `90 00` |
| `coax pcsc` | PC/SCソケット生成 PASS |
| B25実デコード | PASS（13.36MB/s、スクランブルビットクリア） |
| PSIサニタイズ | PASS（先頭PAT、153 PMT、CA記述子除去、CRC再計算） |
| MPEG-2実デコード | PASS（1440x1080、281フレームを4.813秒で処理、58.38fps） |
| H.264 720p 3Mbps | PASS（85.94fps、合成YUV） |
| 24時間 / 再起動 / 熱 | 未実施（Gate 1） |

**注意**: Gate 0のPASSは「動く」ことの確認であり、「実時間で継続できる」ことの証明ではない。

**2026-12-13 ベンチ追記**: `bench-app`のヘッドレス測定では、デコード単体は**2.4x**（572 frames / 9.48s content / 3.94s）。初回の1.29xは入力供給の直列化/ドレイン待ちの影響だった。Gate 0の0.97xは`SurfaceView`のvsync律速だった。一方、実時間720p30は**0.93x / 出力18.05fps / ドロップ231**、Surface入力エンコーダ単体は**20.4fps**（720p30/540p30とも）。ByteBuffer入力エンコーダは診断APKで**85.94fps**。ボトルネックはSurface入力のエンコーダパス。詳細は `bench-app/README.md`。

詳細は `docs/PROGRESS.md` を参照。

---

## 3. 全体アーキテクチャ

### 3.1 配置

```mermaid
flowchart LR
  C[CECH-ZD1J] -->|USB 054c:04b2| T[TT01 Android App]
  T --> B[B-CAS / b25]
  B --> S[TsSanitizer]
  S --> X[Media3 TsExtractor]
  X --> D[MPEG-2 Decode]
  D --> G[GL Deinterlace / 720p]
  G --> E[H.264 Encode 3Mbps]
  X --> A[AAC Passthrough]
  E --> M[MediaMuxer MP4]
  A --> M
  M --> L[Local MP4 / 2 days]
  T --> K[Ktor: PWA static + API]
  L --> K
  K -->|HTTPS same-origin| H[TLS frontend<br/>helper or TT01 Caddy]
  H --> P[PWA iPhone / Windows]
  T -. optional future .-> N[Email SMTP]
```

- **TT01本体アプリ**が録画・チャンネルスキャン・予約・MP4保存・API・PWA配信を担う。
- **PWA**は番組表・予約の作成/取消、予約状況・録画一覧の参照、再生、ダウンロード、チャプター編集を担う。
- **TLS終端**はTT01の外（ヘルパー）またはTT01内（Caddy）に置く。PWAとAPIは同一オリジン。
- **Firebaseは使わない。** 動画もメタデータもTT01が唯一の真実源。
- **ライブ/HLSは存在しない。** 再生はMP4のHTTP Rangeリクエストのみ。
- プロセス境界、起動順序、`coax pcsc`と`b25`の接続は `docs/RECORDING_PIPELINE.md` §2 を参照。

### 3.2 コンポーネント

| コンポーネント | 役割 |
|---|---|
| `TunerService` | USBホスト、`coaxd`起動、fd handover、選局、TS取得 |
| `coaxd` | CECH-ZD1J制御、`/stream`、`/cards`、`/tuners` |
| `coax pcsc` | カードをPC/SCソケットとして公開 |
| `b25` | libaribb25 + WinSCard shim。stdin/stdoutでスクランブル解除 |
| `TsSanitizer` | ストリーミングPAT/PMT書換、CA記述子除去、PIDフィルタ、CRC32再計算 |
| `RecordingPipeline` | Media3 TsExtractor、MediaCodecデコード、GL、H.264エンコード、MP4 mux |
| `Scheduler` | 手動予約、EPG予約、競合チェック、開始/停止、再試行、NTP |
| `EpgCollector` | EIT（PID 0x12）取得、ARIB文字デコード、`programs`保存 |
| `ChannelScanner` | `coax scan --discover=ISDBT`、サービス一覧保存 |
| `LocalServer` | PWA静的配信、API、MP4 Range、ダウンロード、状態 |
| `AuthService` | ローカルパスワード認証、セッション、CSRF、レート制限 |
| `StorageManager` | 保持、自動削除、ムーブ状態、チケット |
| `ProcessSupervisor` | coaxd/pcsc/b25の監視・再起動・ログ |
| `MailNotifier` | SMTP/HTTPS APIで完了/失敗/容量不足/熱を通知 |
| `PWA` | 番組表、予約、録画一覧、再生、ダウンロード、チャプター |

### 3.3 技術スタック

| 層 | 技術 |
|---|---|
| TT01アプリ | Kotlin（Java可）、Android SDK 34、minSdk 26、targetSdk 34 |
| 常駐 | Foreground Service、BOOT_COMPLETED、USB_DEVICE_ATTACHED/DETACHED |
| ローカルDB | Room（SQLite） |
| 設定 | DataStore / EncryptedSharedPreferences |
| HTTPサーバー | Ktor CIO（静的PWA、API、Range、TLSは方式A/B/C） |
| HTTPクライアント | OkHttpまたはKtor Client |
| 録画 | Media3 `TsExtractor`、MediaCodec（MPEG-2 decode / H.264 encode）、MediaMuxer |
| 画像 | MediaCodec/MediaMetadataRetrieverでサムネイル |
| 認証 | ローカルパスワード（PBKDF2-HMAC-SHA256） + HttpOnlyセッション |
| PWA | Vite + React + TypeScript + Tailwind CSS |
| ネイティブ | coaxd、coax、b25（armv7静的バイナリ） |
| TLS | TT01のローカルCA証明書（既定）、ヘルパーのTailscale Serve/Caddy、またはTT01上のCaddy DNS-01 |
| VPN | Tailscale（TT01 + iPhone + Windows） |
| メール | SMTP（Gmail/Brevo/SendGrid等） |
| ビルド | Gradle Wrapper + Android SDK（Android Studio不要） |

- PWAはHLS.jsを使わない。MP4の`<video>`再生のみ。
- Firebase SDKは使わない。
- サムネイルはTT01内に保存。Firebase Storageは使わない。

### 3.4 Android権限 / Manifest

| 権限/機能 | 用途 |
|---|---|
| `INTERNET` | Ktor、coaxd、VPN、メール |
| `ACCESS_NETWORK_STATE` | ネットワーク状態、VPN検知 |
| `FOREGROUND_SERVICE` | 常駐録画サービス |
| `RECEIVE_BOOT_COMPLETED` | 再起動後の予約再登録 |
| `android.hardware.usb.host`（feature） | CECH-ZD1J |
| `WAKE_LOCK` | 録画中のスリープ防止 |
| `ACCESS_WIFI_STATE` / `CHANGE_WIFI_STATE` | WifiLock |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | バッテリー最適化除外（該当する場合） |
| `POST_NOTIFICATIONS` | 常駐通知（API 33+） |
| `SCHEDULE_EXACT_ALARM` | 正確な予約（API 31+。TT01は26だが将来用） |

- `MainActivity`は`singleTask`。
- `USB_DEVICE_ATTACHED`の`device_filter.xml`に`vendor-id=054c`, `product-id=04b2`。
- `INTERNET`権限がないと、coaxdのlocalhost bindやKtorが失敗する（Gate 0で確認済み）。

### 3.5 デプロイ方式

#### 方式A: TT01単体＋ローカルCA（既定・推奨）

```text
iPhone/Windows
  │ HTTPS https://tt01.<tailnet>.ts.net:8443
  ▼
TT01 Ktor :8443（ローカルCA証明書）
  ├─ PWA static
  └─ /api/v1
```

- TailscaleアプリはVPN接続とMagicDNSを提供する。TLS終端はしない。
- PCでローカルCAとサーバー証明書（SAN: `tt01.<tailnet>.ts.net`）を生成し、サーバー証明書/鍵だけをTT01へ配置。CA鍵はPC/オフラインで保管。
- iPhone/WindowsにCA証明書をインストールし、信頼させる。
- PWA/APIは同一オリジン。Cookieセッション。
- 追加ハードウェア/ドメイン不要。CAのインストールだけが手間。
- iOSのService Worker/パスワードCookieは、信頼済みCAのHTTPSで動作する。
- CAは10年、サーバー証明書は1年（iOSの825日制限を避ける）。期限切れ前に更新。tailnet名が変わったらSANを更新して再発行。

#### 方式B: 常時稼働ヘルパー（公開信頼TLS）

```text
iPhone/Windows
  │ HTTPS https://dvr.<tailnet>.ts.net
  ▼
ヘルパー（Pi/NAS/PC）
  │ Tailscale Serve / Caddy
  ▼ HTTP
TT01 Ktor :8080
  ├─ PWA static
  └─ /api/v1
```

- ヘルパーが公開信頼のTLSを終端。証明書は自動更新。
- CAインストール不要。追加ハードウェアが必要。
- ヘルパーはTT01と同じLANに置く。遠隔地に置くと二重ホップ。

#### 方式C: TT01単体＋独自ドメインCaddy DNS-01

- 独自ドメインとDNS APIが必要。
- Let's Encrypt証明書をDNS-01で取得/更新。
- PWA/API同一オリジン。CAインストール不要。
- 追加ハードウェア不要だが、証明書更新の自動化が必要。

#### 方式D: 自己署名（CA未インストール、非推奨）

- ブラウザ警告、Service Workerの失敗、Cookieの`Secure`問題。
- 使わない。方式AでCAを信頼させる。

---

## 4. 録画パイプライン

### 4.1 基本フロー

```text
手動予約（TT01本体）
  → 予約時刻にTune
  → coaxd /stream（TS）
  → b25（スクランブル解除、stdin/stdout）
  → TsSanitizer（PAT/PMT書換、CA記述子除去、PIDフィルタ、CRC再計算）
  → TSチャンク（5分単位、リング最大2GB）へ書き込み
  → バッチワーカーがチャンクを順に読み、
      Media3 TsExtractor → MediaCodec MPEG-2デコード
      → GLデインターレース / 720pスケール
      → MediaCodec H.264 720p30 3Mbps
      → MediaMuxer MP4（1番組1ファイル）
  → MP4検証（moov/duration/再生）後にTSチャンクを削除
  → ローカル保存（2日/4時間/6GB）
```

- **TSは一時チャンクのみ**。フルTSを1本保存しない。5分チャンクをリング状に保持し、変換済みから削除する。
- バッチワーカーは`ChunkDataSource`でチャンクを連結し、Media3には連続TSとして見せる。次のチャンクが未完成なら待つ。
- バッチワーカーは録画中から起動してよい。変換が追いつかない場合はリングに溜め、録画終了後にドレインする。
- リングが上限（2GB/約20分）に達したら、録画をpartialで停止する（TSを捨てない）。
- 録画開始時は、PAT/PMTが揃うまで待ってから本記録を開始する。
- 主サービスはチャンネルスキャンで選択した`serviceId`を使用する。
- 音声はAACをパススルー。再エンコードしない。
- 映像は1440x1080i→720p30。ハードウェアデコード/エンコードを使う。
- MP4は変換完了時にfinalizeする。クラッシュ時はTSチャンクから再変換できる。
- **リアルタイム出力は要求しない**。1.12xの変換容量でよく、夜間バッチで完了すればよい。
- 1番組60分まで。60分超は外部ストレージ対応までMVP外。

### 4.2 デマルチプレクサ

- 第一候補: **Media3 `TsExtractor`**。
  - ブロッキング`DataReader` + `DefaultExtractorInput`でストリームから直接読む。
  - `ExtractorOutput`/`TrackOutput`で映像/音声サンプルと`MediaFormat`を取得。
  - `SeekMap.Unseekable`でライブ扱い。
- バッチでは`ChunkDataSource`が5分TSチャンクを連結し、`TsExtractor`には連続TSとして見せる。次のチャンクが未完成ならブロックする。
- 前段の`TsSanitizer`で、選択サービスのみにPIDフィルタし、PMTのCA記述子を除去する。
- 自作TS demuxは、Media3でPTS/PMT更新/ARIB固有の挙動が扱えない場合の代替。
- `MediaExtractor`はパイプ/追記ファイルに弱いため使わない。

詳細は `docs/RECORDING_PIPELINE.md`。

### 4.3 映像/音声

- 映像: MediaCodec `video/mpeg2` → Surface → GL → 720p30 → MediaCodec `video/avc` 3Mbps。
- デインターレース: まずハードウェア/デコーダの自動処理を確認。だめならGLSLのボブ（720p30）。
- 音声: AACパススルー。`csd-0`がなければADTSから生成。
- 字幕/多重音声/データ放送は対象外。最初の音声PIDのみ。
- 720p60はGate 1で1.3x以上の余裕がある場合のみ。
- **2026-12-13 実測**: Surface入力のH.264エンコーダは720p30/540p30とも約20.4fpsで頭打ち。エンコーダ本体（ByteBuffer入力）は85.94fps。次の候補は**ByteBuffer入力**（デコード→YUVスケール→エンコード）。
- ByteBuffer実時間720p30（60s連続）: **0.969x**、出力29.24fps（壁）/30.18fps（コンテンツ）、ドロップ0、入力58.48fps。
- ByteBuffer容量720p30: **1.120x**、出力33.82fps、ドロップ0、**YUVスケール1.97ms/frame**、エンコード0.78ms/frame、入力67.63fps。
- 汎用Javaスケーラ25.9ms → 専用8/9・2/3スケーラ12.5ms → **NEON直接スケーラ1.97ms**。エンコーダも速い。
- **デコーダのByteBuffer出力が67.6fpsで頭打ち**。`KEY_OPERATING_RATE`・入力8・出力待ち0usのチューニングでも67.30fpsで改善なし。
- `glReadPixels`ハイブリッド: 720p **28.08ms/frame**、540p **22.47ms/frame**。出力18.29/21.44fps。FAIL。
- ImageReaderハイブリッド: 720p **17.53fps**、540p **23.70fps**。RGBA→NV12が10.04/5.91ms。FAIL。
- **判定: TT01単体で720p30/1.2xはNo-Go**。最良はByteBuffer経路の1.12x（実時間0.97x、ドロップ0）。

### 4.4 性能とバックプレッシャー（バッチ）

- **録画側**はTSチャンクを書き続ける。変換が1.0xを下回っても、リング（最大2GB/約20分）が吸収する。
- リングが上限に達したら、**録画をpartialで停止**する（TSパケットは捨てない）。`speed_ratio`ではなくリング残量で判定する。
- **変換ワーカー**は1.12x容量。リアルタイムの期限はなく、夜間/アイドルにドレインする。
- 熱対策: **80°Cで変換を一時停止、70°Cで再開**。録画は継続。バッチなので遅延は許容。
- 出力側（映像）はフレームを間引ける。音声は捨てない。ドロップ率5%超で`degraded`、20%超で停止。
- 目標: **60分番組を90分以内に変換**、MP4再生、TS削除、ピーク使用量**6.5GB未満**、85°C未満。
- ベンチ: ByteBuffer **1.120x**（容量）、実時間0.969x、ドロップ0。バッチなら1.12xで十分。
- `glReadPixels`/ImageReaderは遅いため不採用。Surface入力は20fps上限のため不採用。

### 4.5 1チューナーの制約

- 同時に録画できるのは1サービス。
- 予約が重なる場合は、予約作成時に警告し、保存を拒否する。
- チャンネルスキャンは録画中に実行しない。予約が近い場合は延期する。
- 録画中の別サービス選択は不可。
- スキャンは`X-Coax-Priority`の負の値で実行し、録画が始まったら中断する。

### 4.6 失敗時の扱い

- チューナーUSB切断、選局失敗、TS欠落、B-CAS抜去、MP4 finalize失敗を検知する。
- 録画失敗はメール通知し、開始時は再試行する。
- 録画中の失敗は、その時点までのMP4をfinalizeし、`partial`として残す（可能なら再生）。
- 再試行は開始時のみ。録画途中の再開は同一MP4へ追記しない（PTS/PSIの連続性が壊れるため）。将来、セグメント分割＋結合で対応。
- ディスク残量が1GBを下回る場合、古い未ダウンロードを削除してから開始する。それでも不足なら停止。
- 熱85°C超で安全に停止する。

---

## 5. チャンネルスキャン / 番組表 / 予約

### 5.1 チャンネルスキャン

- TT01本体の管理メニューから実行する。
- 同梱の`coax`クライアントで `coax scan --discover=ISDBT --output - --priority -100` を実行する。
  - `--discover=ISDBT` で地上波のみ。CECH-ZD1JはISDB-T専用。
  - `--output -` でJSONを標準出力へ。
  - `--priority -100` で録画にチューナーを譲る。
- 結果JSONから`networkId`、`transportStreamId`、`serviceId`、サービス名、周波数を保存する。
- スキャンは録画中・予約直前には実行しない。予約が近い場合は延期。
- 結果はRoom DBに保存する。Firestoreへは同期しない。
- ユーザーは管理メニューで主サービスを選択する。
- 再スキャン時は `(networkId, transportStreamId, serviceId)` で同一性を判定し、予約を壊さない。
- サービスが消えた場合、その予約は失敗時に明確なエラーを出す。

### 5.2 予約

- 予約項目: サービス、開始日時、録画時間、前後マージン、タイトル。
- 番組表（EIT）から、番組名・開始時刻・長さを引き継いで作成する。
- 予約の作成・取消はPWAとTT01本体の両方から行える。
- 予約作成時に1チューナーの競合をチェックする。
  - 区間: `[start - marginBefore, start + duration + marginAfter]`。
  - 重複時は保存を拒否し、既存予約を表示する。自動解決はしない。
- 60分を超える番組は、開始から60分で打ち切る（UIに注記する）。
- 予約の変更（時刻・長さの編集）は行わず、取消して作り直す。
- 「今すぐN分録画」を管理メニューに用意する（テスト/臨時録画）。
- 予約状態: `scheduled` / `recording` / `completed` / `failed` / `canceled` / `missed`。

### 5.3 番組延長

- EPGは取得するが、番組延長の追従は未実装。
- 番組表の開始・終了は取得時点のEITの値で、変更は自動反映されない。
- ユーザーが録画時間を多めに設定するか、必要なら予約を作り直す。
- 将来、EITの更新で延長を検知し、予約を自動で伸ばす。

### 5.4 時刻

- 予約はUTC epoch millisで保存し、表示はローカル時刻。
- 起動時と1日1回NTP同期する。
- 時刻変更を検知したら、次の予約を再スケジュールする。
- 録画開始は `AlarmManager.setExactAndAllowWhileIdle` + Foreground Service。
- 再起動後は`BOOT_COMPLETED`で予約を再登録する。

### 5.5 EPG取得

- EIT（PID 0x12）はクリア送出のため、B-CASカードもb25も使わない。
- チャンネルごとに `coaxd /stream` を約25秒受信し、EITのpresent/followingとscheduleを取り込む。
- 取得した番組は `programs` テーブルへ `(service_id, event_id, start_at)` をキーに保存する。過去24時間より古い行は削除する。
- 録画中はチューナーを譲るためEPG取得を中断する。録画開始時も取得中のスキャンを止める。
- 自動取得はアイドル時に1時間間隔。失敗時は10分後に再試行する。手動更新はPWAの「EPG更新」。
- PWAは日付とサービスで絞って番組表を表示し、番組を選んで予約できる。

---

## 6. 保存 / 保持 / ムーブ

### 6.1 保存形式

- 録画はMP4（H.264/AAC）。
- **TSは一時チャンクのみ**（`staging/<recordingId>/chunk_00001.ts`、5分単位）。MP4検証後に削除する。
- TSチャンクのリングは**最大2GB/約20分**。変換が追いつかない場合のバッファであり、永続保存ではない。
- ファイル名: `YYYYMMDD_HHMM_<serviceId>_<id>.mp4`。
- 一時ファイル: `<id>.mp4.tmp`。finalize/検証後にrename。
- メタデータ: 録画ID、サービス、開始日時、長さ、サイズ、SHA-256、状態、作成日時、ダウンロード日時、ムーブ状態、コピー制御。
- ジョブ状態: `RECORDING` → `PENDING` → `TRANSCODING` → `DONE` / `FAILED`。`FAILED`はTSチャンクを保持して再試行できる。

### 6.2 保持

- MP4の保持は**2日**、**1日2時間以下**、**最大4時間/約5.4GB**、**6GBソフトリミット**。
- 9GB空きのうち、Android/TSリング用に約1〜2GBを残す。空きが**1GB**を下回る場合は新規録画を開始しない。
- TSリングは**最大2GB**。MP4の6GBソフトリミットとは別枠だが、**TSリング2GB + 空き1GB**を確保するため、録画/変換中は古いMP4を優先的に削除する。この間のMP4実効上限は6GBより低くなってよい。
- ムーブ確認済みは即時〜猶予（24時間）後に削除。
- 未ダウンロードが上限を超えた場合、古い順に削除する。
- 録画中のファイルと変換中のTSは削除しない。
- 削除前にメール通知する。
- **1番組60分まで**。60分を超える番組は録画しない（外部ストレージ対応までMVP外）。

### 6.3 ムーブ1回（2段階確認）

状態機械:

```text
AVAILABLE
  → TICKET_ISSUED
  → DOWNLOADING
  → MOVED
  → DELETED
```

`AWAITING_CONFIRM`はPWA側のUI状態（「保存を確認しました」待ち）であり、サーバーの`moveState`には持たせない。

1. PWAが `POST /api/v1/recordings/{id}/download-ticket` でチケットを取得。
2. TT01が32バイト乱数のチケットを発行（6時間有効、セッション束縛、ハッシュ保存）。TTL内はRange再試行に同じチケットを使える。
3. PWAが `GET /api/v1/recordings/{id}/download?ticket=...` でMP4をダウンロード。
4. ダウンロード後、PWAで「保存を確認しました」を表示。
5. ユーザーがFiles/エクスプローラーで再生確認し、`POST /api/v1/recordings/{id}/move/confirm` を送る。
6. TT01が状態を`MOVED`にし、ダウンロード/ストリームAPIを無効化。
7. 猶予（24時間）後にファイルを削除。状態を`DELETED`に。
8. 失敗・中断時はチケットを再発行して再試行。ファイルは削除しない。
9. 確認後でも、猶予内はTT01管理メニューで「ムーブ取消」ができる（個人利用の救済）。取消時は状態を`AVAILABLE`に戻し、削除ジョブをキャンセルして、ストリーム/ダウンロードを再開する。

- iPhoneはSafariのダウンロードマネージャ→Filesで保存。PWA内のオフラインライブラリは作らない。
- Windowsはブラウザのダウンロードで保存。
- ダウンロード後、ムーブ確定と猶予を経てTT01側のMP4は消える。クライアント側のファイルは消さない。
- サーバーは「送信完了」を削除トリガーにしない。

---

## 7. 再生 / ダウンロード / チャプター

### 7.1 再生

- 録画済みMP4のみ。
- PWAの`<video>`でHTTP Range再生。
- HLSは使わない。
- TT01の同一オリジンHTTPS（ヘルパーまたはTT01 Caddy）から配信。
- シーク、再生位置の記憶（端末ローカル）、再生速度、全画面、PiP。
- 同時視聴は本人1人。
- ライブ、追っかけ、チャンネル切替はなし。
- `moov`が末尾の場合、iPhone/Windowsの初回再生/シークをGate 1で測る。問題があればfaststartリマックス。

### 7.2 ダウンロード

- `POST /api/v1/recordings/{id}/download-ticket` → チケット。
- `GET /api/v1/recordings/{id}/download?ticket=...` → MP4。
- `Content-Disposition: attachment`、`Content-Length`、`X-Recording-SHA256`、`Cache-Control: no-store`。
- Range対応（チケット有効中）。中断時は同じチケットで再試行可。
- ダウンロード完了後にサーバー側を削除しない。ユーザー確認後にムーブ。
- 失敗時は再試行可能。

### 7.3 サムネイル / チャプター

- サムネイルは録画開始後10秒程度のフレームから生成。
- チャプターは**MVPでは手動**。PWAで追加/編集/削除。
- CMは除去しない。MP4は変更しない。
- チャプターはDB（`chapters`）に保存。
- 将来、自動CM検出を追加する（`chapterSource=auto`）。

---

## 8. 認証 / TLS / VPN / Firebase

### 8.1 認証

- 利用者は本人1人。TT01内の**ローカルパスワード**で認証する。WebAuthn/パスキーは使わない。
- 初期設定:
  1. TT01管理メニューで「初期パスワードを発行」。
  2. 画面に12文字以上のランダムパスワードを表示。
  3. PWAでパスワードを入力してログイン。
  4. 初回ログイン後に任意のパスワードへ変更する。
- 保存: PBKDF2-HMAC-SHA256、210,000回、16バイトsalt、32バイトhash。salt/hash/iterationsのみ保存。
- 210,000回はTT01のCPUに合わせた初期値。ログインが1〜2秒に収まる範囲で調整する。
- パスワードポリシー: 12文字以上。ランダム生成を既定。
- ログイン: `POST /auth/login`。失敗5回/分でレート制限、5分ロックアウト。
- セッション: 32バイト乱数、SHA-256ハッシュでDB保存、HttpOnly/Secure/SameSite=Lax、30日、ログイン時にローテーション。
- CSRF: `X-CSRF-Token`。
- パスワード変更: 現在のパスワードを要求。
- パスワード忘れ: TT01の管理メニュー（物理アクセス）で再発行。全セッション失効。
- TOTP/2段階認証はMVP外（将来オプション）。

### 8.2 セッション

- Cookie: `HttpOnly`, `Secure`, `SameSite=Lax`, `Path=/`, 30日。
- セッショントークンはハッシュでDB保存。ローテーション/失効可能。
- CSRF: `X-CSRF-Token`ヘッダ。SameSite=Laxと併用。
- ログアウトでセッション失効。
- パスワード再発行で全セッションを失効。

### 8.3 TLS

- TailscaleアプリはVPN接続とMagicDNSを提供する。TLS終端や`tailscale serve`/`tailscale cert`は提供しない。
- **方式A（既定）**: TT01のKtorがローカルCA証明書でHTTPS :8443。`tt01.<tailnet>.ts.net`のSAN。CAをiPhone/Windowsに信頼させる。
- **方式B**: 常時稼働ヘルパー（Pi/NAS/PC）でTailscale Serve/Caddy。公開信頼TLS。CAインストール不要。
- **方式C**: TT01上にCaddy等を置き、独自ドメイン＋DNS-01でLet's Encrypt。`https://dvr.example.com:8443`。
- **方式D（非推奨）**: CA未インストールの自己署名。Service Worker/ブラウザ警告の問題。
- パスキーをやめたため、公開信頼証明書は必須ではない。ただしローカルCAのインストールは必要。
- PKCS12のパスワードはEncryptedSharedPreferences/Keystoreで保護する。
- TLS終端がヘルパーの場合、TT01のKtorはヘルパーからのみアクセスできるようバインドする。
- HSTSは`max-age=86400`程度の短めから始める。証明書更新失敗時のロックアウトを避ける。

### 8.4 VPN

- TailscaleをTT01、iPhone、Windowsに導入。
- TT01をインターネットへ直接公開しない。ポート開放なし。
- Tailscale ACLで本人端末のみ許可。
- PWA/APIは同一オリジンのHTTPS。VPN外からは到達不可。
- ヘルパーを使う場合、ヘルパーもtailnetに入れる。
- TT01のTailscaleが不安定な場合、ルーター/ヘルパーをサブネットルーターにする。

### 8.5 Firebase

- **MVPでは使わない。**
  - Firebase Hosting: PWA/API同一オリジンのため不要。
  - Firebase Auth: ローカルパスワード + セッションで代替。
  - Firestore: Roomが唯一の真実源。二重管理を避ける。
  - Storage: 動画を置かない。サムネイルもTT01内。
  - Functions: 使わない。メールはTT01からSMTP/HTTPS API。
- 将来、メタデータの外部バックアップが必要になった場合のみ、TT01からの**書き込み専用ミラー**としてFirestoreを追加する。PWAは読まない。
- 動画をFirebase Storageに置かない理由: 1時間1.35GB、下り無料枠を超える。A4「無料」に反する。
- A4の「無料」は、Firebaseを使わないことで満たす。Firebase無料枠の範囲内で使う必要はない。

---

## 9. データモデル

### 9.1 Room（唯一の真実源）

| テーブル | 主なフィールド |
|---|---|
| `channels` | `id`, `physicalChannel`, `frequencyHz`, `networkId`, `transportStreamId`, `name`, `lastScannedAt` |
| `services` | `id` (`networkId:tsId:serviceId`), `channelId`, `serviceId`, `name`, `type`, `remoteControlKeyId`, `defaultFlag`, `available` |
| `reservations` | `id`, `serviceId`, `startAtUtc`, `durationSec`, `marginBeforeSec`, `marginAfterSec`, `title`, `priority`, `status`, `retryCount`, `lastError`, `createdAt`, `updatedAt` |
| `recordings` | `id`, `reservationId`, `serviceId`, `title`, `startAtUtc`, `endAtUtc`, `durationMs`, `sizeBytes`, `path`, `sha256`, `status`, `moveState`, `videoCodec`, `audioCodec`, `width`, `height`, `fps`, `bitrate`, `thumbnailPath`, `copyControl`, `createdAt`, `completedAt`, `downloadedAt`, `movedAt`, `deletedAt`, `deleteReason` |
| `chapters` | `id`, `recordingId`, `startMs`, `endMs`, `title`, `type`, `source`, `createdAt` |
| `programs` | `service_id`, `event_id`, `start_at`, `duration_sec`, `title`, `description`, `genre`, `free_ca`, `updated_at`（PKは`service_id,event_id,start_at`） |
| `auth` | `id`, `passwordHash`, `salt`, `iterations`, `createdAt`, `updatedAt`, `lastLoginAt` |
| `sessions` | `id`, `tokenHash`, `createdAt`, `expiresAt`, `lastSeenAt`, `userAgent`, `revokedAt` |
| `downloadTickets` | `id`, `recordingId`, `tokenHash`, `sessionId`, `createdAt`, `expiresAt`, `usedAt` |
| `events` | `id`, `type`, `recordingId`, `reservationId`, `message`, `createdAt` |
| `settings` | `key`, `value` |
| `scanRuns` | `id`, `startedAt`, `finishedAt`, `foundChannels`, `foundServices`, `rawJsonPath` |

- `recordings.path`は内部用。APIには出さない。
- `recordings.status`: `recording` / `completed` / `partial` / `corrupt` / `failed`.
- `recordings.moveState`: `available` / `ticket_issued` / `downloading` / `moved` / `deleted`.
- `reservations.status`: `scheduled` / `recording` / `completed` / `failed` / `canceled` / `missed`.

### 9.2 ファイル

- MP4: `/data/data/<app>/files/recordings/<id>.mp4`
- 一時: `/data/data/<app>/files/recordings/<id>.mp4.tmp`
- サムネイル: `/data/data/<app>/files/thumbs/<id>.jpg`
- ログ: `/data/data/<app>/files/logs/`
- TLSサーバー証明書/鍵（方式A/B/C）: `/data/data/<app>/files/tls/`（CA鍵は置かない）
- バックアップ: `/data/data/<app>/files/backup/`（手動書き出し）

---

## 10. API

### 10.1 共通

- Base: `/api/v1`
- 認証: セッションCookie（HttpOnly/Secure/SameSite=Lax） + POSTは`X-CSRF-Token`。
- エラー: `{"error":{"code":"...","message":"...","requestId":"..."}}`。
- 日時: UTC epoch millis。
- Range: `Accept-Ranges: bytes`, `206`, `Content-Range`, `Content-Length`, `ETag`, `If-Range`。
- レート制限: ログイン5回/分（5分ロックアウト）、API 60回/分。
- ログ: `X-Request-Id`。

### 10.2 認証

| Method | Path | 用途 |
|---|---|---|
| POST | `/auth/login` | パスワード検証、セッション発行 |
| POST | `/auth/logout` | セッション失効 |
| GET | `/auth/session` | 現在のセッション、CSRFトークン |
| POST | `/auth/password` | パスワード変更（現在のパスワード必要） |

### 10.3 参照/録画

| Method | Path | 用途 |
|---|---|---|
| GET | `/status` | チューナー、B-CAS、温度、空き容量、録画状態、バージョン |
| GET | `/channels` | 物理チャンネル一覧 |
| GET | `/services` | サービス一覧 |
| GET | `/epg?from=&to=&serviceId=` | 番組表（EIT） |
| GET | `/epg/status` | EPG取得の進捗・最終取得時刻 |
| POST | `/epg/refresh` | EPG取得を開始 |
| GET | `/reservations` | 予約状況 |
| POST | `/reservations` | 番組表から予約を作成 |
| DELETE | `/reservations/{id}` | 予約を取消 |
| GET | `/recordings` | 録画一覧 |
| GET | `/recordings/{id}` | 録画詳細 |
| GET | `/recordings/{id}/stream` | MP4 Range再生 |
| POST | `/recordings/{id}/download-ticket` | ムーブ用チケット |
| GET | `/recordings/{id}/download?ticket=...` | ムーブ用ダウンロード |
| POST | `/recordings/{id}/move/confirm` | ムーブ確定 |
| POST | `/recordings/{id}/move/cancel` | ムーブ取消（猶予内） |
| GET | `/recordings/{id}/chapters` | チャプター一覧 |
| POST | `/recordings/{id}/chapters` | チャプター追加 |
| PATCH | `/recordings/{id}/chapters/{chapterId}` | チャプター変更 |
| DELETE | `/recordings/{id}/chapters/{chapterId}` | チャプター削除 |
| GET | `/logs?tail=200` | ログ（秘匿情報除去済み） |
| GET | `/healthz` | ヘルパー/監視用の最小ヘルス |

- 予約の作成・取消はAPIで提供する（PWAの番組表から）。録画開始/停止とチャンネルスキャンはAPIに公開せず、TT01本体の管理メニュー内で完結する。
- 予約の作成はサービス、開始時刻、録画時間（1〜60分）、タイトルを受け取り、競合を409で返す。
- HLS/ライブ用エンドポイントは存在しない。
- `/healthz`は認証なしだが、最小限の`{"ok":true}`のみ。

### 10.4 ダウンロード/ムーブの詳細

- チケット: 32バイト乱数、6時間有効、セッション束縛、ハッシュ保存。1録画・1セッションに束縛し、TTL内はRange再試行可。ムーブ確定/期限で無効化。
- ダウンロードはチケット必須。チケットなし/期限切れ/他セッションは403。
- `move/confirm`はチケット発行後（`ticket_issued`/`downloading`）なら成功。冪等。確認ダイアログで「ダウンロードと再生確認が済んでいる」ことを明示する。
- `move/cancel`は`moved`かつ猶予内のときだけ成功。
- `moved`後は`stream`/`download`を403。
- ファイル削除は猶予ジョブ（24時間）で行う。

---

## 11. UI

### 11.1 TT01本体（Android TV）

- 初回セットアップ: ネットワーク、B-CAS状態、チャンネルスキャン、TLS/パスワード、VPN、メール。
- 管理メニュー:
  - チャンネルスキャン（進捗/結果）
  - サービス選択（主サービス）
  - 手動予約（サービス、開始日時、録画時間、マージン、タイトル）
  - 予約一覧（変更・削除、競合表示）
  - 今すぐN分録画
  - 録画状態、空き容量、温度、ログ
  - パスワード変更/再発行（全セッション失効）
  - ムーブ取消（猶予内）
- D-padで操作しやすい大きなボタン/フォーカス。
- 日時入力は数値ピッカー/プリセットで負担を減らす。
- 録画は本体のみ。PWAから開始/停止しない。

### 11.2 PWA（iPhone / Windows）

- ログイン（パスワード）。
- 予約状況の参照と、番組表からの予約作成/取消。
- 番組表（日付・サービス切替、EPG更新、番組詳細）。
- 録画一覧、再生、ダウンロード。
- ダウンロード後の「保存を確認」→ムーブ確定。
- チャプター表示/追加/編集。
- 再生位置の記憶（端末ローカル）。
- 設定（通知、VPNホスト、ログ、パスワード変更）。
- ライブ/追っかけ画面はなし。
- iOSのダウンロード制約を明記。
- 対応: iOS 16+ Safari / Windows 10+ ChromeまたはEdge（Windows Hello）。

### 11.3 デザイン

- 日本語UI、モバイルファースト。
- ダークモード。
- アクセシビリティ: コントラスト、文字サイズ、キーボード操作、D-pad。
- PWAホーム画面追加。
- CSP: `default-src 'self'; img-src 'self' data:; media-src 'self'; connect-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; font-src 'self'`.
- サードパーティスクリプトなし。

---

## 12. セキュリティ

### 12.1 認証/セッション

- ローカルパスワード（12文字以上） + PBKDF2-HMAC-SHA256（210,000回、salt 16B、hash 32B）。
- ログイン失敗5回/分でレート制限、5分ロックアウト。
- セッションCookieはHttpOnly/Secure/SameSite=Lax、30日、ローテーション。
- POSTはCSRFトークン。
- パスワード再発行で全セッション失効。
- WebAuthn/パスキーは使わない。

### 12.2 ネットワーク

- TT01をインターネットへ直接公開しない。ポート開放なし。
- Tailscale ACLで本人端末のみ。
- ヘルパーを使う場合も、TT01へはヘルパー/tailnetのみ。
- Android 8.0はEOL。不要アプリを入れず、LAN/VPN内に隔離。
- セットアップ後はADBを無効化。

### 12.3 ファイル/API

- 録画ファイルはID参照。パスをAPIに出さない。
- パストラバーサル対策（`..`/絶対パス拒否）。
- ダウンロードチケットは32バイト乱数、ハッシュ保存、6時間有効、1録画/1セッション束縛。TTL内はRange再試行可。ムーブ確定/期限で無効化。
- Rangeの`Content-Range`/`Content-Length`を厳密に。
- ログからAPDU/鍵/トークン/チケットを除去。
- B-CASのAPDUを外部送信しない。
- サービスアカウント鍵は使わない（Firebase不採用のため）。

### 12.4 端末/鍵

- APK署名鍵とTLS鍵/CA鍵を安全に保管。
- TLSサーバー鍵（方式A/B/C）はアプリ専用領域、権限600。**CA鍵はTT01に置かず、PC/オフラインで保管する。**
- パスワード忘れ/紛失時はTT01管理メニューで再発行し、全セッション失効。
- ヘルパーを使う場合、ヘルパーもパッチ/更新。

---

## 13. 運用 / 信頼性

### 13.1 常駐

- Foreground Service + 常駐通知。
- `BOOT_COMPLETED`、`USB_DEVICE_ATTACHED`、`USB_DEVICE_DETACHED`レシーバ。
- WakeLock、WifiLock、バッテリー最適化除外。
- HDMI-CECの自動電源OFF/入力切替を無効化。
- 画面消灯でも録画継続。

### 13.2 熱/電源

- 電源付きUSBハブ、5Vファン、放熱、UPS。
- 温度監視（`/sys/class/thermal`または`HardwarePropertiesManager`）。
- 警告75°C、停止85°C。
- 停電時は`.tmp`をcorruptとして残し、再起動後に通知。
- 60分/24時間の熱試験をGate 1で実施。

### 13.3 ストレージ

- 2日/4時間/6GB。80%で警告。
- ムーブ確認済みは猶予後に削除。
- 残量1GB未満で古い未ダウンロードを削除。
- 録画中のファイルは削除しない。

### 13.4 通知

- SMTP（Gmailアプリパスワード/Brevo/SendGrid等）またはHTTPS API。
- 録画完了/失敗/容量不足/熱/カード異常。
- 送信失敗はリトライし、ローカル通知/PWAステータスにも残す。
- 認証情報はEncryptedSharedPreferences/Keystoreで保護。

### 13.5 監視

- PWAの`/status`: チューナー/B-CAS/温度/空き容量/録画状態/最終ハートビート。
- ログ: リングバッファ、`/logs`（認証必須、末尾200行）。
- ハートビートはTT01内に保存。外部監視が必要ならメール/ヘルパー。
- Firebaseへは送らない。

### 13.6 バックアップ

- Room DB、設定、パスワードハッシュ/salt（auth）、TLS証明書/サーバー鍵（CA鍵はオフライン保管）、APK署名鍵、ヘルパー設定。
- 週1/変更時。暗号化ZIPでTT01外へ。
- 録画MP4は2日保持のため対象外。必要ならムーブ。
- 復元手順は`docs/OPERATIONS.md`。

### 13.7 更新

- APKサイドロード。`adb install -r`。
- 旧APKを保管し、ロールバック可能に。
- DBマイグレーション（Room）。
- 更新後に10分テスト録画。
- バージョンはPWA/`/status`で確認。

### 13.8 USB権限

- 再起動後のUSB権限自動復帰をGate 1で検証する。
- 失敗時は「USBを許可してください」通知を出し、管理メニューへ誘導。
- 無人運用のGo/No-Go。不合格時はUPS運用/root/mini PCを検討。

---

## 14. Gate 1 / テスト計画

### 14.1 最重要: バッチ変換

- **60分録画**: TSチャンクがリング（2GB/約20分）に収まり、partial停止しない。
- **バッチ変換**: 60分番組を**90分以内**にMP4化。ドロップ0.1%未満、A/V同期±100ms、MP4再生/シーク。
- **容量**: TSリング+MP4のピークが**6.5GB未満**、空き**1GB以上**。
- **熱**: 80°Cで変換を一時停止、70°Cで再開し、最終的に完了する。録画は継続。
- **再起動**: TSチャンクから変換を再開できる。MP4は`.tmp`から復旧または再変換。
- 不合格時: 画質低減、外部ストレージ、mini PCを検討。

**2026-12-13 bench結果（参考）**:

- デコード単体（ヘッドレス）: **2.4x**。PASS。
- Surface入力の実時間720p30: **0.93x / 18.05fps / ドロップ231**、エンコーダ単体**20.4fps**。FAIL（不採用）。
- ByteBuffer入力: 容量**1.120x / 33.82fps / ドロップ0 / 入力67.63fps**。実時間60s **0.969x / 29.24fps（壁） / ドロップ0**。
- デコーダチューニング: **67.30fps**。改善なし。
- `glReadPixels`: 720p **28.08ms/frame**、540p 22.47ms。ImageReader: 720p **17.53fps**、540p 23.70fps。FAIL（不採用）。
- **バッチ採用により1.2xは必須ではない。ByteBuffer1.12xで60分番組のバッチ成立を検証する。**

### 14.2 信頼性

- 再起動後のUSB権限（5/5）。
- USB抜去/再挿入、B-CAS抜去/再挿入、信号断。
- 24時間稼働+予約2回。
- 電源断→`.tmp`/TSチャンク→復帰。
- 熱60分。

### 14.3 保持/ムーブ

- 2日/4時間/6GBの自動削除。
- TSチャンクがMP4検証後に削除される。
- 60分超の予約が拒否される。
- iPhone/Windowsのダウンロード→確認→削除。
- 中断/失敗/再試行。
- 再ダウンロード不可。

### 14.4 認証/ネットワーク

- パスワードログイン/セッション（iPhone/Windows）。
- VPN外不可/VPN内可。
- ローカルCAの信頼/HTTPS/証明書。

### 14.5 スキャン/予約

- `coax scan --discover=ISDBT`。
- 主サービス選択。
- 予約/競合/変更/削除。
- PWAで予約状況参照。

詳細は `docs/TEST_PLAN.md`。

---

## 15. ロードマップ

| Phase | 内容 | 目安 |
|---|---|---|
| 0 | Gate 0（USB/B-CAS/B25/PSI/MPEG-2/H.264） | 完了 |
| 1 | **Gate 1: バッチパイプライン**（5分TSチャンク、変換、容量/熱） | 2〜4週間 |
| 2 | チャンネルスキャン、手動予約、競合、再試行 | 2週間 |
| 3 | Ktor API、PWA（予約状況/録画一覧/再生/ダウンロード） | 3〜4週間 |
| 4 | パスワード認証、TLS/CA、VPN、メール | 2週間 |
| 5 | 24時間/再起動/熱、ムーブ、運用 | 2週間 |
| 将来 | EPG、AI推薦、チャプター自動化、60分超/外部ストレージ | 未定 |

- 実時間1.2xはNo-Goのため、Phase 1は**バッチ方式**で進める（ADR-016）。
- Phase 1のGate 1がNo-Goなら、Phase 2以降の前に外部ストレージ/mini PCを再決定する。
- PWA/予約はGate 1合格後に着手する。

---

## 16. 将来拡張: EPG / AI推薦

MVPではEPGを実装しない。将来、次の形で追加する。

```text
EPG（番組表）
  → 番組名・説明・ジャンル・出演者
  → AI RecommendationProvider
  → おすすめスコア/理由
  → PWAに表示
  → ユーザーが録画予約
  → TT01本体で予約実行
```

- `ProgramCatalog`インターフェースを追加する。
- `RecommendationProvider`は外部AI APIを想定。
- AIに渡すのは番組名・説明・ジャンル・出演者まで。映像・音声は渡さない。
- AIプロバイダ、APIキー、予算、プライバシーは実装時に決定する。
- 予約モデルは`programId`と`source`を追加できる形にしておく。
- PWAからの予約作成は将来拡張で追加する（MVPでは本体のみ）。
- Firebaseには依存しない。

---

## 17. リスク / 未決事項

### 17.1 リスク

| リスク | 影響 | 対策 |
|---|---|---|
| 実時間性能が1.2xに届かない | バッチ遅延/リング溢れ | 実測: ByteBuffer1.120x、実時間0.969x。**バッチ採用で1.2xは必須にしない**。夜間変換、リング2GB、溢れ時はpartial停止。 |
| Surface入力エンコーダが20fps上限 | 720p30不可 | 実測20.4fps。ByteBuffer入力に切替済み。 |
| ByteBufferのデコーダ出力が67.6fps | 60分変換に約54分 | 期限なし。夜間/アイドルにドレイン。チューニングは67.3fpsで改善なし。 |
| ハイブリッドreadbackが遅い | 720p30不可 | `glReadPixels` 28ms、ImageReader 17.5fps。不採用。 |
| TSリング/内蔵容量 | 録画停止/容量不足 | 5分チャンク、リング最大2GB、空き1GBフロア、1番組60分上限。 |
| チャンク境界/再起動 | 変換やり直し | TSチャンクを保持し、MP4 `.tmp`から再変換。成功後にTS削除。 |
| デコードがフィールド出力で律速 | 1x割れ | ヘッドレス2.4xで問題なし。 |
| 再起動後のUSB権限 | 無人録画不可 | Gate 1。UPS/root/mini PC。 |
| 熱throttling | 変換遅延/停止 | 80°Cで変換一時停止、70°Cで再開。録画は継続。 |
| MP4 moov末尾 | 再生開始/シーク遅い | faststartリマックス。 |
| iOSのダウンロード完了不明 | ムーブ誤確定 | 2段階確認、Filesで再生確認、猶予取消。 |
| TLS/ローカルCAの信頼 | ログイン不可/警告 | CAを端末に信頼、またはヘルパー公開信頼cert。 |
| パスワード総当たり/漏えい | 不正アクセス | PBKDF2、12文字以上、レート制限、VPN限定。 |
| Tailscale Androidの安定性 | リモート不可 | ヘルパー/ルーターのサブネットルーター。 |
| 1チューナー競合 | 予約失敗 | 予約時に拒否。 |
| 2日/4時間/6GBの解釈 | 容量不足/早消し | A5を確認。通知。 |
| MP4クラッシュ時の破損 | 録画損失 | finalize、partial、将来fMP4。 |
| メールSMTPの制約 | 通知不達 | プロバイダ選定、ローカル通知併用。 |
| Android 8.0 EOL | セキュリティ | LAN/VPN隔離、不要アプリなし、ADB無効化。 |
| コピー制御/法務 | 法的リスク | 個人利用・非共有・自主規制。回避実装なし。 |

### 17.2 未決事項

1. A5は「2日/1日2時間以下（最大4時間）」でよいか。「合計2時間」か。
2. TLS終端はヘルパー（Pi/NAS/PC）か、TT01単体＋独自ドメインCaddyか。
3. Gate 1不合格時の代替は、**バッチ方式（5分TSチャンク、TT01内蔵、1番組60分）を採用**（ADR-016）。60分超の外部ストレージ対応は将来。
4. 720p30でよいか。720p60は性能次第か。
5. チャプターはMVP手動でよいか。自動CM検出は将来か。
6. メールSMTPプロバイダ。
7. ヘルパーを追加できるか（常時稼働のPi/NAS/PC）。
8. ローカルCAをiPhone/Windowsに信頼させる運用でよいか（端末追加時の手順含む）。
9. TOTP/2段階認証を将来追加するか。

---

## 18. 成果物 / 参照

| パス | 内容 |
|---|---|
| `docs/CECH-ZD1_TT01_DVR_Design.md` | 本設計書 v1.5 |
| `docs/REVIEW_2026-12-13.md` | v1.0レビュー |
| `docs/RECORDING_PIPELINE.md` | 録画パイプライン詳細 |
| `docs/TEST_PLAN.md` | Gate 1受入試験 |
| `docs/OPERATIONS.md` | 運用/保守/バックアップ/復旧 |
| `docs/SUBTITLES.md` | ARIB字幕の技術メモ（MVP外） |
| `docs/ADR.md` | アーキテクチャ決定記録 |
| `docs/PROGRESS.md` | Gate 0/ベンチの実測記録 |
| `bench-app/README.md` | ベンチAPKの使い方と結果 |
| `bench-app/out/zd1-bench.apk` | ベンチAPK |
| `diag-app/out/zd1-diag.apk` | 診断APK |
| `diag-app/src/.../MainActivity.java` | 診断アプリ |
| `diag-app/build.ps1` | APKビルド/インストール（TT01限定） |
| `diag-app/bin/armeabi-v7a/libcoaxd.so` | coaxd |
| `diag-app/bin/armeabi-v7a/libcoax.so` | coax client |
| `diag-app/bin/armeabi-v7a/libb25.so` | b25 |
| `native/winscard_coax.c` | PC/SC shim |
| `native/build-b25.ps1` | b25ビルド |
| `tools/build-coaxd.ps1` | coaxdビルド |

### 参照

- coax: https://github.com/Till0196/coax
- libaribb25: https://github.com/tsukumijima/libaribb25
- Media3: https://developer.android.com/media/media3
- Tailscale: https://tailscale.com/
- CECH-ZD1J: Sony torne USB地デジチューナー
- TT01: DOCOMOテレビターミナル

---

## 19. 法務 / ライセンス

- 個人利用・再配布なし・LAN/VPN内に限定する。
- B-CASカードを認定機器以外で使用することは、B-CAS契約約款に抵触する可能性がある。自己責任で運用する。
- コピー制御（ダビング10等）を回避する実装は行わない。
- コピー制御記述子を読み、アプリ内の自主規制として扱う。
- CMは除去しない。
- `coax` / `coaxd` はApache-2.0 / GPL-2.0。`coaxd`はGPL-2.0-onlyを含む。再配布時はソース提供条件を確認する。
- `libaribb25`はISCライセンス。
- Media3 / Ktor / Caddy / Tailscaleは各ライセンスに従う。PBKDF2はJDK標準。
- FFmpegを使う場合（faststart等）はLGPL/GPLに注意する。
- 本設計は法的助言ではない。公開サービス化・不特定多数への配信は行わない。

---

## 20. 結論

本設計は、CECH-ZD1J + TT01で、**手動予約録画・MP4保存・VPN経由のムーブ1回ダウンロード**に絞った自宅DVRである。

- ライブ/HLS/追っかけは実装しない。
- 録画はTT01本体のみ。PWAは予約状況の参照、録画一覧、再生、ダウンロード、チャプター編集。
- 動画はTT01に2日/4時間/6GB。ムーブ確認後に削除。
- PWAとAPIは同一オリジン。FirebaseはMVPでは使わない。
- 認証はローカルパスワード + HttpOnlyセッション。
- TLSはTT01のローカルCA（既定）、ヘルパー、または独自ドメインCaddy。
- 将来、EPGとAI推薦を追加できるインターフェースを残す。

**Gate 1の結論: バッチ方式を採用する。**  
2026-12-13のベンチでは、デコード単体は**2.4x**でPASSしたが、Surface入力の実時間720p30は**0.93x / 18fps / ドロップ231**、エンコーダ単体は**20.4fps**でFAILした。ByteBuffer入力はエンコーダ0.78〜0.80ms/frame、NEONスケール1.97ms/frameまで速くなったが、デコーダのByteBuffer出力が67.6fpsで頭打ちとなり、容量**1.120x**、実時間60s **0.969x**（ドロップ0）。`glReadPixels`/ImageReaderも1.2x未達だった。  
ただし、**バッチ方式にはリアルタイムの期限がない**。1.12xの変換容量で、5分TSチャンクをリング（最大2GB）に置き、変換が追いつかなければ夜間にドレインすればよい。1番組60分まで、TSはMP4検証後に削除する。熱throttling時は80°Cで変換を一時停止し、70°Cで再開する。これにより、**TT01内蔵ストレージのみでも1時間番組の720p30録画・変換が成立する**見込み。60分超の番組は外部ストレージ対応までMVP外とする。

---

## 付録A: 要件トレーサビリティ

| 要件 | 設計 | 試験 |
|---|---|---|
| A1 チャンネルスキャン/サービス選択 | §5.1, §11.1 | G1-20 |
| A2 ライブなし | §1, §7.1 | — |
| A3 ムーブ1回 | §6.3, §10.4 | G1-14/15/16 |
| A4 ローカル優先/無料 | §3, §8.5 | G1-14/15 |
| A5 2日/2時間/4時間/6GB | §0.1, §6.2 | G1-13 |
| A6 録画は本体のみ | §5.2, §10.3 | G1-21 |
| 720p/3Mbps | §4.3, §4.7 | G1-01/02/04 |
| 1時間で1時間 | §4.4, §14 | G1-01/02 |
| 予約/競合/再試行 | §5.2, §4.6 | G1-21 |
| メール通知 | §13.4 | G1-22 |
| パスワード認証 | §8.1/8.2 | G1-17/18 |
| VPN/HTTPS | §8.3/8.4 | G1-19 |
| 保持/削除 | §6.2 | G1-13 |
| チャプター | §7.3 | G1-04（手動） |
| 24時間/再起動/熱 | §13 | G1-06/10/11 |

---

## 付録B: 用語

| 用語 | 意味 |
|---|---|
| TS | MPEG-2 Transport Stream。放送波の多重ストリーム。 |
| PAT | Program Association Table。プログラムとPMT PIDの対応。 |
| PMT | Program Map Table。映像/音声/PCRのPIDと記述子。 |
| PCR | Program Clock Reference。時刻同期。 |
| PES | Packetized Elementary Stream。映像/音声のパケット。 |
| PTS/DTS | Presentation/Decoding Time Stamp。 |
| B25 | ARIB STD-B25。MULTI2スクランブル解除。 |
| B-CAS | 放送カード。 |
| ムーブ | サーバーからクライアントへ移し、サーバー側を削除する操作。 |
| PBKDF2 | パスワードハッシュの鍵導出関数。 |
| ローカルCA | 自前の認証局。端末に信頼させる。 |
| SAN | 証明書のSubject Alternative Name。ホスト名を入れる。 |
| faststart | MP4のmoovを先頭へ移動し、再生開始を速くする。 |
| Gate 1 | 実装後の実機受入試験。 |

---

## 付録C: 主な修正点

### v1.4の主な修正点

1. ByteBufferデコーダのチューニング（`KEY_OPERATING_RATE`、入力8、出力待ち0us）は67.30fpsで改善なし。
2. `glReadPixels`ハイブリッドは720p 28.08ms/frame、540p 22.47ms/frameでFAIL。
3. ImageReaderハイブリッドは720p 17.53fps、540p 23.70fpsでFAIL。
4. 最良はByteBuffer 1.120x、実時間60s 0.969x、ドロップ0。
5. **TT01単体720p30/1.2xはNo-Go**。mini PC（N100/QSV）または1.12x受容の判断へ。

### v1.3の主な修正点（履歴）

1. `bench-app`を追加し、デコード/GL/エンコード/mux/合成モードを実測。
2. デコード単体は2.4xでPASS。SurfaceViewの0.97xはvsync律速。
3. 実時間720p30は0.93x / 18fps / ドロップ231でFAIL。
4. Surface入力エンコーダ単体は20.4fps（720p30/540p30とも）でFAIL。
5. ByteBuffer入力エンコーダは85.94fps。次の候補をByteBuffer入力パイプラインに変更。
6. ByteBuffer実時間720p30は0.961x、容量1.122x。NEONスケール1.95ms/frame、エンコード0.70〜0.98ms/frame。
7. 新ボトルネックはデコーダのByteBuffer出力67.7fps。次はSurfaceデコード→GL readbackのハイブリッド、またはデコーダ出力チューニング。
8. 不合格時のmini PC/オフライン変換を再確認。

### v1.2の主な修正点（履歴）

1. 認証をWebAuthnパスキーから**ローカルパスワード + HttpOnlyセッション**に変更。
2. パスワードはPBKDF2-HMAC-SHA256（210,000回、salt 16B、hash 32B）で保存。レート制限/ロックアウト。
3. TLSは**TT01のローカルCA証明書**を既定に。ヘルパー/独自ドメインCaddyは代替。
4. TailscaleアプリはVPN/MagicDNSのみで、TLS終端はしないと明記。
5. WebAuthn4J/RP ID/セットアップコード/パスキーUIを削除。
6. データモデルを`credentials`→`auth`に変更。
7. 受入試験をパスキーからパスワード/CA信頼に変更。

### v1.1の主な修正点（履歴）

1. A5を2日/1日2時間以下/最大4時間/6GBに修正。
2. PWA/APIを同一オリジンに変更。Firebase Hosting/Auth/FirestoreをMVP外に。
3. Tailscale Serve/certのAndroid非対応を反映。ヘルパー/独自ドメインCaddyに変更。
4. ムーブをユーザー確認の2段階に変更。
5. Media3 TsExtractorを第一候補に。
6. 720p30を第一候補に。
7. チャプターを手動MVPに。
8. データモデルをchannels/servicesに分離。
9. APIをv1、認証/チケット/ムーブ確定/エラー形式付きに。
10. Gate 1をPhase 1の最初に置き、Go/No-Goを明記。
11. レビュー/パイプライン/試験/運用/ADRを追加。
