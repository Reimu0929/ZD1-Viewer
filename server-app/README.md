# ZD1 DVR Android サーバーアプリ

CECH-ZD1J（torne）を DOCOMO TT01（Android TV 8.0）で録画サーバー化する、TT01 側の常駐アプリです。設計書 v1.6 / ADR-016 のバッチ方式（5 分 TS チャンク → H.264/AAC MP4）を、Android Studio なしの `aapt` / `javac` / `d8` ビルドで実装しています。

- パッケージ: `com.hakurei.zd1dvr`
- APK: `server-app/out/zd1-dvr.apk`
- minSdk 26 / targetSdk 34 / armeabi-v7a
- 同梱ネイティブ: `coaxd` / `coax` / `b25` / NEON NV12 スケーラ

TT01 のホームでは **TVview** と表示されます。ライブ視聴とリモコン操作は
[`docs/TVVIEW_OPERATIONS.md`](../docs/TVVIEW_OPERATIONS.md) を参照してください。

## 1. できること

- USB `054c:04b2` の CECH-ZD1J を開き、`coaxd` に USB fd を SCM_RIGHTS で渡す。
- `coax pcsc` を起動し、`b25` が B-CAS カードでスクランブル解除する。
- `coaxd /stream` の TS を `b25` → ストリーミング `TsSanitizer` に通し、5 分チャンクとして保存する。
- チャンクをバッチ変換する。
  - MPEG-2 1440x1080 を ByteBuffer デコード
  - NEON で 1280x720 NV12 へスケール（フォールバックは Java）
  - MediaCodec H.264 720p30 / 3Mbps でエンコード
  - AAC はパススルー（ADTS から `csd-0` を生成）
  - MediaMuxer で 1 番組 1 MP4
- MP4 を検証し、SHA-256 とサムネイルを作り、成功後に TS チャンクを削除する。
- EIT（PID 0x12）から番組表（EPG）を取得し、SQLite に保持する。EIT はクリア送出なので B-CAS 不要。
- Foreground Service + `BOOT_COMPLETED` + `USB_DEVICE_ATTACHED/DETACHED`。
- 同一オリジンの HTTP/HTTPS サーバー。
  - PWA（`webui/`）の静的配信
  - パスワード認証（PBKDF2-HMAC-SHA256 30,000回。TT01実測 直接約1.6秒 / Tailscale Serve経由約2.3秒。旧210,000回のハッシュはログイン成功時に自動再ハッシュ）
  - HttpOnly / SameSite=Lax セッション Cookie、CSRF トークン
  - 番組表（日付・チャンネル切替、2時間前以降のみ表示、チャンネル折りたたみ、ワンセグ除外、番組詳細、EPG更新）と予約の作成/取消
  - 録画一覧、Range 再生、ムーブ用ダウンロードチケット、ムーブ確定/取消
  - チャプター、ログ、ステータス、予約参照
- Android TV 管理 UI。
  - USB 許可、接続確認、パスワード再発行
  - 今すぐ録画（1/5/10/30/60 分）、録画停止、変換再試行
  - チャンネルスキャン（UHF 13〜52）、主サービス選択
  - 予約追加/削除（PWA の番組表からも作成/取消可能）
  - SMTP 通知設定、HTTPS/TLS 設定、ログ表示

## 2. ビルド

```powershell
cd C:\Users\Hakurei\Documents\ZD1
.\server-app\build.ps1
```

TT01 のみにインストール（`model:TT01` 以外には触りません）:

```powershell
.\server-app\build.ps1 -Install -Serial 192.168.0.250:5555
```

署名不一致時:

```powershell
.\server-app\build.ps1 -Install -Uninstall -Serial 192.168.0.250:5555
```

## 3. 初期設定

1. TT01 で **TVview** を開き、リモコンの決定キーで **DVR管理（USB許可・スキャン）** を選ぶ。
2. `USBを許可` を押し、システムダイアログで OK（可能なら「常にこの USB デバイスにデフォルトで使用」をチェック）。
3. パスワードを決める。
   - 自分で決める: `パスワードを設定` → 12文字以上を2回入力。
   - ランダム発行: `パスワード再発行` → `発行`。画面に16文字が出る。
   - 設定後は30日間HttpOnlyセッションCookieでログイン状態を維持します。
4. `チャンネルスキャン` を実行する。UHF 13〜52 を順に調べるため数分かかる。
5. サービス一覧から主サービスを選び、`主サービスに設定`。
6. `今すぐ録画` で 1 分テスト録画。録画終了後、自動で変換が始まる。
7. PWA を開く: 画面に表示される `http://192.168.0.250:8080`。
8. 初期パスワードでログイン。設定からパスワード変更推奨（この画面には再発行時のみ表示）。

> 録画の開始/停止とチャンネルスキャンは TT01 本体の管理メニューだけです。予約は PWA の番組表から作成/取消できます（設計 A6 v1.6）。

## 4. PWA / API

### 認証

```powershell
$s = New-Object Microsoft.PowerShell.Commands.WebRequestSession
Invoke-RestMethod -Uri http://192.168.0.250:8080/api/v1/auth/login `
  -Method Post -ContentType 'application/json' `
  -Body '{"password":"YOUR_PASSWORD"}' -WebSession $s
```

レスポンスの `csrfToken` を、POST/PATCH/DELETE の `X-CSRF-Token` に付けます。

### 主な API

| Method | Path | 用途 |
|---|---|---|
| POST | `/api/v1/auth/login` | ログイン |
| POST | `/api/v1/auth/logout` | ログアウト（CSRF 必須） |
| GET | `/api/v1/auth/session` | セッション/CSRF 確認 |
| POST | `/api/v1/auth/password` | パスワード変更 |
| GET | `/api/v1/status` | サーバー/チューナー/録画/変換/容量 |
| GET | `/api/v1/epg?from=&to=&serviceId=` | 番組表（EIT） |
| GET | `/api/v1/epg/status` | EPG 取得の進捗・最終取得時刻 |
| POST | `/api/v1/epg/refresh` | EPG 取得を開始 |
| GET | `/api/v1/reservations` | 予約一覧 |
| POST | `/api/v1/reservations` | 番組表から予約を作成（CSRF 必須） |
| DELETE | `/api/v1/reservations/{id}` | 予約を取消（CSRF 必須） |
| GET | `/api/v1/recordings` | 録画一覧 |
| GET | `/api/v1/recordings/{id}` | 録画詳細 |
| GET | `/api/v1/recordings/{id}/stream` | MP4 Range 再生 |
| POST | `/api/v1/recordings/{id}/download-ticket` | ムーブ用チケット（6 時間） |
| GET | `/api/v1/recordings/{id}/download?ticket=...` | MP4 ダウンロード |
| POST | `/api/v1/recordings/{id}/move/confirm` | ムーブ確定 |
| POST | `/api/v1/recordings/{id}/move/cancel` | 猶予内のムーブ取消 |
| GET/POST | `/api/v1/recordings/{id}/chapters` | チャプター一覧/追加 |
| PATCH/DELETE | `/api/v1/recordings/{id}/chapters/{chapterId}` | 変更/削除 |
| GET | `/api/v1/channels` / `/services` | 参照 |
| GET | `/api/v1/logs?tail=200` | ログ末尾 |
| GET | `/api/v1/healthz` | 認証なしヘルス |

`/api/v1/recordings/{id}/thumbnail` はサムネイル JPEG を返します。

### 番組表 / 予約

```powershell
# 今日 0:00〜24:00（epoch millis）の番組表
$from = [DateTimeOffset]::Now.Date.ToUnixTimeMilliseconds()
$to = $from + 24*60*60*1000
Invoke-RestMethod -Uri "http://192.168.0.250:8080/api/v1/epg?from=$from&to=$to" -WebSession $s

# EPG 取得を開始（録画中は 409）
Invoke-RestMethod -Uri http://192.168.0.250:8080/api/v1/epg/refresh `
  -Method Post -Headers @{ 'X-CSRF-Token' = $csrf } -WebSession $s

# 番組を予約（durationSec は 60〜10800）
$body = @{ serviceId = '32705:32705:3080'; startAt = $start; durationSec = 1800; title = '番組名' } | ConvertTo-Json
Invoke-RestMethod -Uri http://192.168.0.250:8080/api/v1/reservations `
  -Method Post -ContentType 'application/json' -Body $body `
  -Headers @{ 'X-CSRF-Token' = $csrf } -WebSession $s
```

- `GET /api/v1/epg/status` は `scanning` / `done` / `total` / `lastScanAt` / `lastError` / `programs` を返します。
- 予約は `serviceId` + `startAt` で一意に扱い、実際の番組時間が重複する別予約とは 409 で競合します。連続番組（Aの終了＝Bの開始）は予約可能で、録画は前30秒から開始し、番組終了の5秒後まで録画します（`marginAfterSec=5`）。
- 開始時刻が過去でも、番組が放送中なら「現在から番組終了まで」に切り詰めて予約できます。終了済みの番組は400になります。
- 1予約の合計は最大180分です。15分を超える予約は**15分パートに自動分割**されます（例: 60分→4パート）。単一の連続MP4は約650MBでTT01のMediaMuxerが停止することがあるため、パートごとに変換・TS削除します。
- Windowsヘルパーで変換する場合: **`tools\zd1-pc-transcode.cmd` をダブルクリック**（`-ExecutionPolicy Bypass` で起動）。TUIで録画を選ぶと、TS取得→エンコード→アップロード→`/finalize`まで1回で完結します。`-Id`を指定すれば選択を省略できます。
- TUIは全体プログレスバーと、TS取得／エンコード／アップロード／完了処理の4本のフェーズバーを表示します。TSは32MBブロック（`-BlockMiB 8..64`）で取得し、2GiB以降は連続`dd`、60秒停止時は最大3回再試行、部分TSから再開します。
- QSVはMPEG-2デコード→VPP→H.264エンコードのフルGPU経路。終端破損対策として`-err_detect ignore_err -fflags +discardcorrupt`を付け、`faststart`は成功後のremuxで適用します。失敗時はソフトウェアデコード+QSV、libx264へフォールバックします。
- 既存の検証済みMP4があれば取得・エンコードを省略してアップロードから再開します。PWAには「PC変換中」「Intel QSV フルGPU」または「Intel QSV エンコード（CPUデコード）」と％が表示されます。
- `GET /api/v1/status` の `storage` は `mp4Bytes` / `tsBytes` / `thumbnailBytes` / `otherBytes` に分かれ、`externalTranscode` はWindows側の変換フェーズと進捗を返します。
- 本体だけで変換する場合: PWAの「変換を再試行」（`POST /api/v1/recordings/<id>/retry`）。

### Range

`stream` / `download` は `Range: bytes=...` に対応し、`206` / `Content-Range` / `Content-Length` を返します。ムーブ確定後は `403`、ファイル削除後は `410` です。

### ムーブ

1. `download-ticket` で 32 バイト乱数のチケットを取得。
2. `download?ticket=...` で保存。
3. 保存先で再生確認後、PWA の「保存を確認」→ `move/confirm`。
4. `moved` になり再ダウンロード不可。24 時間猶予後に MP4 を削除。
5. 猶予内なら `move/cancel` で `available` に戻せる。

## 5. TLS（方式 A）

PC でローカル CA とサーバー証明書を作り、PKCS12 だけを TT01 に置きます。CA 鍵は TT01 に置かないでください。

```bash
openssl req -x509 -newkey rsa:4096 -sha256 -days 3650 -nodes \
  -keyout zd1-ca.key -out zd1-ca.crt -subj "/CN=ZD1 Local CA" \
  -addext "basicConstraints=critical,CA:TRUE" \
  -addext "keyUsage=critical,keyCertSign,cRLSign"

openssl req -newkey rsa:2048 -sha256 -nodes \
  -keyout tt01.key -out tt01.csr -subj "/CN=tt01.tailnet-name.ts.net"
```

`san.cnf`:

```ini
subjectAltName=DNS:tt01.tailnet-name.ts.net
extendedKeyUsage=serverAuth
basicConstraints=CA:FALSE
keyUsage=digitalSignature,keyEncipherment
```

```bash
openssl x509 -req -in tt01.csr -CA zd1-ca.crt -CAkey zd1-ca.key \
  -CAcreateserial -out tt01.crt -days 365 -sha256 -extfile san.cnf
openssl pkcs12 -export -inkey tt01.key -in tt01.crt \
  -out tt01.p12 -name tt01
```

TT01 へ:

```powershell
adb -s 192.168.0.250:5555 push .\tt01.p12 /data/local/tmp/tt01.p12
adb -s 192.168.0.250:5555 shell run-as com.hakurei.zd1dvr mkdir -p files/tls
adb -s 192.168.0.250:5555 shell run-as com.hakurei.zd1dvr cp /data/local/tmp/tt01.p12 files/tls/server.p12
```

`tools\make-zd1-cert.ps1` でローカルCAとサーバー証明書を作り、`tools\enable-zd1-https.ps1` でTT01へ配布します。

```powershell
.\tools\make-zd1-cert.ps1
.\tools\enable-zd1-https.ps1 -Serial 192.168.0.250:5555 -Port 9443 -PublicUrl https://node.tailcbb149.ts.net:9443
```

**8443はChromecast（Widevine）が使用中**なので、空きポート（例: 9443）を指定してください。iPhone/Windowsには`tools\zd1-ca\zd1-ca.cer`を信頼させます。アプリ内でも `https://<tt01>:9443/zd1-ca.cer` で配布できます。

## 5.5 外部アクセス（既定: Tailscale VPN）

自宅LAN外から使う場合は、**Tailscale VPNを既定**にします。利用者1人・iPhone/Windows・録画MP4のRange再生という要件では、これが最も安全で構成が少ない方法です。

```text
iPhone/Windows
  │ Tailscale VPN（同一tailnet）
  ▼
TT01 server-app :9443（HTTPS）
```

- TT01、iPhone、WindowsにTailscaleを入れ、同じtailnetへ参加。
- TT01のMagicDNS名（例: `tt01.<tailnet>.ts.net`）または `100.x.y.z` でアクセス。
- ルーターのポート開放なし。TT01をインターネットへ直接公開しない。
- Tailscale ACLで本人端末だけ許可。
- 追加のCloudflareアカウント、ドメイン、ヘルパーは不要。

### 接続先

HTTP確認（TLS無効時のみ）:

```text
http://node.tailcbb149.ts.net:8080/
```

PWA/Service Worker/Secure CookieにはHTTPSが必要です。TT01のTailscale Androidアプリには`tailscale serve`/`tailscale cert`がないため、**TT01にローカルCA証明書（PKCS12）を入れる方式**を使います。

- SAN: `node.tailcbb149.ts.net`、`100.118.165.22`、`192.168.0.250`、`127.0.0.1`
- ポート: 9443（8443はChromecastが使用中）
- iPhone/Windowsに`zd1-ca.cer`を信頼させる
- TT01管理UI → `HTTPS/TLS設定`でPKCS12とパスワードを設定
- 公開URL: `https://node.tailcbb149.ts.net:9443`

```text
https://node.tailcbb149.ts.net:9443/
```

証明書の作り方と配布は §5 と `docs/EXTERNAL_ACCESS.md` §0.1〜0.2 を参照してください。

### ポート指定なしのURL（任意: Tailscale Serve + ヘルパー）

ポートなしにしたい場合だけ、常時稼働のWindowsヘルパーでTailscale Serveを終端します。TT01単体では443をbindできません。

```powershell
cd C:\Users\Hakurei\Documents\ZD1
.\tools\setup-tailscale-serve.ps1 -InstallTask
```

- `zd1-proxy.exe`（Range対応リバースプロキシ）を起動。`-ca tools\zd1-ca\zd1-ca.pem` でTT01のローカルCAを信頼
- `tailscale serve --https=443 http://127.0.0.1:18080` を設定
- ポート指定なし: `https://<helper>.<tailnet>.ts.net/`
- TT01管理UI → `外部アクセス設定`:
  - 外部公開URL: 通常は `https://node.tailcbb149.ts.net:9443` のまま
  - ヘルパーURLを`serverUrl`にしたい場合だけ `https://<helper>.<tailnet>.ts.net/`
  - `Cloudflare Tunnel等のHTTPSプロキシの背後` はチェック不要（TLS終端はTT01）
- 状態: `.\tools\setup-tailscale-serve.ps1 -Status`
- 解除: `.\tools\setup-tailscale-serve.ps1 -Reset`
- Windowsヘルパーが起動している間だけ有効。tailnet内だけのURLです。

### 注意

- Tailscaleが切れると外部からアクセスできません。
- Android TVのTailscaleはスリープ/ネットワーク切替で切れる場合があります。TT01のスリープ無効化、HDMI-CEC自動電源OFF無効化を確認してください。
- Tailscale ACLで本人の端末だけを許可してください。
- Cloudflare Tunnel + Accessは「VPNアプリなしの公開URL」が必要な場合だけの代替です。手順は `docs/EXTERNAL_ACCESS.md` に残していますが、既定では使いません。

## 6. 保存場所

```text
/data/user/0/com.hakurei.zd1dvr/files/
  recordings/<id>.mp4          MP4
  recordings/<id>.mp4.tmp      変換中（起動時に削除）
  staging/<id>/chunk_00001.ts  5 分 TS チャンク（変換成功後に削除）
  staging/<id>/chunk_00001.ts.done
  thumbs/<id>.jpg
  logs/dvr.log
  logs/b25-<id>.log
  tls/server.p12
  coaxd/                        coaxd / pcsc ソケット・ログ
```

DB は `databases/zd1dvr.db`（`programs` を含む）。debug ビルドなので `run-as` で取得できます:

```powershell
adb -s 192.168.0.250:5555 exec-out run-as com.hakurei.zd1dvr cat files/logs/dvr.log > dvr.log
adb -s 192.168.0.250:5555 exec-out run-as com.hakurei.zd1dvr cat files/recordings/<id>.mp4 > <id>.mp4
```

## 7. 仕様と現時点の割り切り

設計書 v1.5 との主な差分（実装上の割り切り）:

- HTTP サーバーは **Ktor ではなく、依存なしの Java `ServerSocket` 実装**。Android Studio / Gradle なしでビルドするため。
- DB は **Room ではなく `SQLiteOpenHelper`**。テーブル構成は設計書 §9.1 に準拠。
- TS demux は **Media3 `TsExtractor` ではなく `MediaExtractor`**。5 分チャンクを 1 本ずつ読むため実用上問題ない範囲から開始。
- 変換は**録画終了後に開始**する（録画中の並行変換は未実装）。TS チャンクは変換成功まで保持する。
  - 60 分番組では TS 約 5.8GB + MP4 約 1.25GB が同時に存在し得る。空き 9GB では成立するが、設計の「TS リング 2GB」より大きい。
- 1 分実測では 57.7 秒の MP4 生成に約 72 秒（約 0.8x）。設計の 1.12x より遅いが、60 分番組で 90 分以内の見込み。
- 1080i は **1 フィールド選択（簡易ボブ）** でデインターレースする。動きの多い場面は垂直解像感が落ちる。GL ボブ/ブレンドは将来課題。
- 1 チューナー / 1 サービス / 1 録画。60 分上限。
- 番組表は EIT から取得する。1 チャンネル約 25 秒受信し、録画中は中断する。自動取得はアイドル時に 1 時間間隔。EPG の番組延長追従とキーワード自動予約は未実装。
- ライブ視聴はTT01の **TVview** のみ。PWAでのライブ配信・追っかけ、CM 除去、字幕、多重音声、データ放送は未対応。
- SMTP は STARTTLS / 暗号化 SSL の簡易実装。送信失敗の自動リトライは限定的。
- 設定は `SharedPreferences`（アプリ専用領域）。TLS/SMTP パスワードの Keystore 暗号化は将来対応。
- 現行 APK は `android:debuggable="true"`（`run-as` でDB/ログを取得するため）。本番配布時は外してください。
- PWA は同一オリジン。Firebase は使いません。

## 8. サニタイザ単体テスト

ホストJVMで、実B25出力をストリーミング`TsSanitizer`に通し、出力TSをffprobeで確認できます。

```powershell
cd C:\Users\Hakurei\Documents\ZD1
.\server-app\test-sanitizer.ps1
```

既定入力: `diag-app/sample_clear_b25.ts`、service 3088。出力: `server-app/out/sanitized-test.ts`。
PAT 1プログラム化、PMTのCA記述子除去、映像/AACのみのPIDフィルタを確認します。

## 8.5 EPG パーサ単体テスト

実 TS の EIT をホスト JVM で読み、番組名・説明・時間が取れることを確認します。

```powershell
cd C:\Users\Hakurei\Documents\ZD1
.\server-app\test-epg.ps1
```

既定入力: `diag-app/sample_clear_b25.ts`。EIT はクリアなので、B-CAS なしの `sample_capture.ts` でも通ります。日本語タイトルが 1 件も取れない場合は失敗します。

## 9. トラブルシュート

- **USB 権限がない**: 管理 UI の `USBを許可`。再起動後は Android の USB 権限が復帰しない場合があります（Gate 1 の未確認項目）。
- **B-CAS 未検出**: `/cards` の probe が `present=false` ならカード再挿入。`coaxd` を再起動する場合はアプリを再起動。
- **録画が始まらない**: `/status` の `tuner`、`coaxd`、`usb`、`cardPresent` を確認。サービス未設定ならスキャン。
- **変換が失敗する**: `logs/b25-<id>.log`、`dvr.log`、`/api/v1/logs` を確認。TS チャンクは保持されているので `変換を再試行`。5分チャンクはTT01のMediaExtractorで開けないことがあるため、現在は1分チャンク。PAT/PMTのprogram_numberは1に正規化している（サービスID 39936等の高ID対策）。
- **番組表が空**: PWA の「EPG更新」を押す。録画中は取得できない。`/api/v1/epg/status` の `lastError` と `programs` を確認。チャンネル未スキャンなら先にスキャンする。仕様上、現在より2時間前以前の番組は表示しない（過去日付は空になる）。ワンセグ/データ放送は表示対象外。
- **予約できない**: 開始時刻が過去、60 分超、既存予約との実際の番組時間の重複のいずれか。連続番組（Aの終了＝Bの開始）は予約でき、録画は番組終了時刻で停止します。PWA のトーストに理由が出ます。
- **ログインできない**: 管理 UI でパスワード再発行（全セッション失効）。PWA の Cookie を削除。
- **HTTP に繋がらない**: `adb shell dumpsys activity services com.hakurei.zd1dvr`、`adb logcat -s ZD1DVR`、Tailscale/VPN を確認。

## 10. ライセンス / 注意

- `coax` / `coaxd` は Apache-2.0 / GPL-2.0。`coaxd` は GPL-2.0-only のファイルを含みます。再配布時はソース提供等の条件を確認してください。
- `libaribb25` は ISC ライセンス。
- B-CAS カードを認定機器以外で使用することは契約約款に抵触する可能性があります。個人利用・非再配布・LAN/VPN 内を前提とし、自己責任で運用してください。
- コピー制御は自主規制として `digital_copy_control_descriptor` を読み、`copy_never` はダウンロード不可にしています。DRM ではありません。
