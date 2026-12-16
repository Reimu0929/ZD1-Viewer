# 運用・保守手順書

- 対象: CECH-ZD1J × DOCOMO TT01 自宅DVR
- 版: 1.1（2026-12-13）
- 前提: 設計書 v1.5、`docs/RECORDING_PIPELINE.md`、`docs/TEST_PLAN.md`
- 目的: 24/7運用、初期設定、バックアップ、復旧、セキュリティ、保守を手順化する。

---

## 1. ハードウェア構成

### 1.1 必須

| 品目 | 例 | 理由 |
|---|---|---|
| TT01 | HUAWEI TT01 | 録画ホスト |
| CECH-ZD1J | torne USB地デジチューナー | 受信 |
| B-CAS | 赤カード | 復号 |
| 電源付きUSBハブ | 5V/2A以上、安定供給 | チューナーの給電不足防止 |
| ファン/放熱 | 5V USBファン、放熱パッド | 60分録画の熱対策 |
| UPS | 12V/5V小型UPSまたは無停電電源 | 停電時のMP4破損防止 |
| ネットワーク | Wi-Fi 5GHzまたはUSB有線LAN | 録画/ダウンロードの安定性 |

### 1.2 任意（公開信頼TLSを使う場合）

| 品目 | 例 | 理由 |
|---|---|---|
| 常時稼働ヘルパー | Raspberry Pi 4/Zero 2 W、NAS、常時稼働PC | 方式BでTailscale Serve/Caddyの公開信頼TLSを終端。方式A（ローカルCA）なら不要 |
| 予備のSDカード/SSD | — | ヘルパーの故障対策 |

> **重要**: Tailscale公式AndroidアプリにはCLIがなく、`tailscale serve`/`tailscale cert`はTT01上で実行できない。TT01単体でHTTPSを出す場合は、方式AのローカルCA証明書（§2.5）を使う。公開信頼TLSが必要なら方式B/C。

### 1.3 設置

- TT01とチューナーは風通しの良い場所。ファンの吸排気を塞がない。
- USBハブはTT01のUSBポートから給電し、チューナーはハブへ。
- アンテナ線はチューナーへ。分配器を使う場合はレベルを確認。
- UPSはTT01とハブを接続。チューナーもハブ経由ならUPS対象。
- 有線LANが使える場合は優先。Wi-Fiは5GHz、WifiLockを有効化。

---

## 2. 初期設定

### 2.1 ADB接続

```powershell
adb connect 192.168.0.250:5555
adb devices -l
```

`model:TT01` を確認する。**Xperia（CB512CL8KM / 601SO）にはインストールしない。**

### 2.2 APKインストール

```powershell
cd C:\Users\Hakurei\Documents\ZD1\diag-app
.\build.ps1 -Install -Serial 192.168.0.250:5555
```

- `build.ps1 -Install` は `model:TT01` のみを選択する。
- 署名変更で `INSTALL_FAILED_UPDATE_INCOMPATIBLE` になった場合:

```powershell
.\build.ps1 -Install -Uninstall -Serial 192.168.0.250:5555
```

### 2.3 スリープ/画面/HDMI-CEC

```powershell
adb -s 192.168.0.250:5555 shell settings put global stay_on_while_plugged_in 3
adb -s 192.168.0.250:5555 shell svc power stayon true
```

- 開発者向けオプションの「画面をスリープさせない」も有効化。
- HDMI-CECの自動電源OFF/入力切替を無効化（TV側/ TT01側）。
- 画面消灯でも録画は継続するが、Wi-Fi ADBは切れる場合がある。USB ADBまたは有線LANを推奨。

### 2.4 Tailscale

1. TT01にTailscale公式アプリをインストール（Android TV 8.0対応）。
2. QRコード/コードでサインイン。
3. iPhone/WindowsにもTailscaleをインストールし、同じtailnetへ。
4. TT01の `100.x.y.z` とMagicDNS名を確認。
5. Tailscale ACLで、本人の端末だけがTT01のポートへアクセスできるようにする。

**注意**

- Android TVのTailscaleはVPNサービスとして動作する。常時接続を確認。
- TT01のスリープ/ネットワーク切替でVPNが切れたら再接続。
- 不安定な場合は、ルーター/ヘルパーをTailscaleサブネットルーターにし、TT01へLAN経由でアクセスする。

### 2.5 HTTPS/TLS

Tailscaleアプリは**VPN接続とMagicDNS**を提供する。TLS終端や`tailscale serve`/`tailscale cert`は提供しない。パスキーをやめたため、公開信頼証明書は必須ではない。

#### 方式A: TT01単体＋ローカルCA（既定・推奨）

TT01でローカルCAとサーバー証明書を作り、アプリ内蔵HTTPサーバーをHTTPSで動かす。iPhone/WindowsにCAを信頼させる。

実際の手順（Windows PC）:

```powershell
cd C:\Users\Hakurei\Documents\ZD1
.\tools\make-zd1-cert.ps1
.\tools\enable-zd1-https.ps1 -Serial 192.168.0.250:5555 -Port 9443 -PublicUrl https://node.tailcbb149.ts.net:9443
```

- `make-zd1-cert.ps1` がCA（10年）とサーバー証明書（365日）を作り、`server.p12` と `zd1-ca.cer` を出力する。
- SAN: `node.tailcbb149.ts.net`、`100.118.165.22`、`192.168.0.250`、`127.0.0.1`
- `enable-zd1-https.ps1` が `server.p12` を `files/tls/` へ置き、`tls_enabled=true`、`tls_port=9443`、`public_url` を設定して再起動する。
- **8443はChromecast（Widevine）が使用中**。空きポートを `adb shell netstat -tln | grep LISTEN` で確認する。
- PKCS12のパスワードは `tools\zd1-ca\server-password.txt` に保存される（端末側のSharedPreferencesにも保存）。
- `https://node.tailcbb149.ts.net:9443` がPWA/APIの同一オリジン。
- **CA秘密鍵は `tools\zd1-ca\ca.pfx`（パスワードは`ca-password.txt`）にあり、TT01には置かない。** TT01にはサーバー証明書/鍵（`server.p12`）だけを置く。
- CAを信頼しない端末では警告が出る。Service Worker/`Secure` Cookieのために必ず信頼させる。

**iPhone（初回のみ）**:

1. Safariで `https://node.tailcbb149.ts.net:9443/zd1-ca.cer` を開く。警告が出たら「詳細を表示」→「このWebサイトを表示」。
   - 警告を避けたい場合は、Windowsヘルパー起動中に `https://s9408602.tailcbb149.ts.net/zd1-ca.cer` を使う。
2. 設定 → 一般 → VPNとデバイス管理 → ダウンロード済みプロファイル → 「ZD1 Local CA」→ インストール。
3. 設定 → 一般 → 情報 → 証明書信頼設定 → 「ZD1 Local CA」を有効化。
4. Safariで `https://node.tailcbb149.ts.net:9443/` を開く。鍵アイコンが正常ならOK。
5. 共有 → ホーム画面に追加。

**Windows**:

```powershell
Import-Certificate -FilePath .\tools\zd1-ca\zd1-ca.cer -CertStoreLocation Cert:\CurrentUser\Root
```

- tailnet名が変わった場合は、SANを更新してサーバー証明書を再発行する（`make-zd1-cert.ps1 -DnsName ...`）。
- CAは10年、サーバー証明書は365日（iOSの825日制限を避ける）。期限前に再発行する。

#### 方式B: 常時稼働ヘルパー（Tailscale Serve + ローカルプロキシ）

ヘルパー（Pi/NAS/PC）をtailnetに入れ、Tailscale ServeでTLS終端する。クライアントのCAインストールは不要（Tailscale証明書が有効）。

Tailscale Serveはリモートのtailnet IP/ホスト名を直接targetにするとタイムアウトするため、ローカルの`zd1-proxy.exe`を経由する。

```text
https://<helper>.<tailnet>.ts.net/
  └─ Tailscale Serve :443
       └─ 127.0.0.1:18080（zd1-proxy.exe、-caでTT01のローカルCAを信頼）
            └─ https://<tt01>.<tailnet>.ts.net:9443
```

```powershell
cd C:\Users\Hakurei\Documents\ZD1
.\tools\setup-tailscale-serve.ps1 -InstallTask
```

- `zd1-proxy.exe` は `-ca tools\zd1-ca\zd1-ca.pem` でTT01のサーバー証明書を検証する。
- `tailscale serve --bg --https=443 http://127.0.0.1:18080`
- ログオン時の自動起動をHKCU Run（または管理者ならタスク）に登録。
- 状態: `.\tools\setup-tailscale-serve.ps1 -Status`
- 解除: `.\tools\setup-tailscale-serve.ps1 -Reset`
- ヘルパーはTT01と同じLANに置く。遠隔地に置くと二重ホップ。
- ヘルパーが落ちると503/502。ポートなしURLはヘルパー起動中だけ有効。

#### 方式C: TT01単体＋独自ドメインCaddy DNS-01

- 独自ドメイン（例: `dvr.example.com`）を用意。
- DNS-01でLet's Encrypt証明書を取得できるCaddy等をTT01上で動かす。
- `https://dvr.example.com:9443` でPWA/APIを同一オリジン配信。
- 証明書更新（90日）を自動化。
- ドメイン/DNS APIの管理が必要。

#### 方式D: 自己署名（CA未インストール、非推奨）

- ブラウザ警告、Service Workerの失敗、`Secure` Cookieの問題。
- 使わない。方式AでCAを信頼させる。

### 2.6 パスワード設定 / ログイン

1. TT01管理メニューでパスワードを設定する。
   - 「パスワードを設定」で自分で12文字以上を2回入力する。
   - または「パスワード再発行」で12文字以上のランダムパスワードを発行する。
2. 設定/発行すると全セッションが失効する。
3. iPhone/WindowsでPWAを開き、パスワードを入力。
4. 以降はHttpOnly/Secure/SameSite=LaxセッションCookie（30日）でログイン状態を維持。
5. パスワード変更はPWAのアカウント設定、またはTT01管理メニューの「パスワードを設定」で行う。
6. 2台目も同じパスワードでログイン（パスワードは端末ごとではない）。
7. パスワードは12文字以上。PBKDF2-HMAC-SHA256で保存。

**Cookie/公開鍵認証について**

- ログイン後はHttpOnly/Secure/SameSite=LaxのセッションCookie（30日、ログイン時ローテーション）を使う。毎回パスワードを入力する必要はない。
- パスキー/WebAuthnはMVP外。Tailscaleで端末自体を認証し、アプリはパスワード+Cookieで守る構成で十分。
- パスワードレスにしたい場合は、WebAuthn（RP IDは`https://<helper>.<tailnet>.ts.net`）またはTOTPを将来追加できる。

**忘れた場合**

- TT01の管理メニュー（物理アクセス）で「パスワード再発行」。
- 全セッションが失効する。PWAは再ログイン。
- リモートからのリセットは不可。

### 2.7 チャンネルスキャン

1. TT01管理メニュー→「チャンネルスキャン」。
2. `coax scan --discover=ISDBT` が実行される（UHF 13〜52）。
3. ch21/ch22のサービス名/IDを確認。
4. 主サービスを選択。
5. 予約を作成し、10分テスト録画。

**注意**

- スキャンはチューナーを占有する。録画中/予約直前は実行しない。
- スキャンは負の優先度で実行し、録画が始まったら中断する。

### 2.8 メール通知

- SMTPプロバイダを設定（Gmailアプリパスワード / Brevo / SendGrid等）。
- 送信元/宛先、TLSポートを設定。
- テスト送信を実行。
- 認証情報はEncryptedSharedPreferences/Keystoreで保護。
- 送信失敗時はローカル通知＋PWAステータスにも残す。

### 2.9 初期テスト

- 10分録画→再生。
- 予約録画→実行。
- ダウンロード→確認→削除。
- パスワードログイン。
- VPN外/内のアクセス。
- 再起動→USB権限。

---

## 3. 日常運用

### 3.1 録画

- 予約はPWAの番組表から作成/取消できる。録画開始/停止とチャンネルスキャンはTT01本体の管理メニューで行う。
- 予約時に1チューナーの競合を確認。実際の番組時間が重複する予約は拒否するが、連続番組（Aの終了＝Bの開始）は許可し、録画は前30秒から開始して番組終了の5秒後まで録画する。
- 放送中の番組は「現在から番組終了まで」に切り詰めて予約できる。終了済みの番組は予約不可。
- 1予約の合計は最大180分。15分超は**15分パートに自動分割**する（例: 60分→4パート）。各パートは約2GBのTS / 約330MBのMP4で、変換後にTSを削除するため内部ストレージでも長尺番組を扱える。
- Windowsヘルパーで変換: **`tools\zd1-pc-transcode.cmd` をダブルクリック**。TUIの`↑↓`で録画を選び、EnterでTS取得→エンコード→アップロード→`/finalize`まで実行する。全体バーと4フェーズバーを表示する。
- コマンドライン実行: `tools\zd1-pc-transcode.cmd -Id <録画ID> -Password <パスワード>`。`-ListOnly`で候補一覧、`-NoTui`でプレーン表示。
- TSは32MBブロック（`-BlockMiB`）で取得。2GiB以降も取得でき、60秒停止時は最大3回再試行、部分TSや検証済みMP4から再開する。
- QSVはフルGPU経路（失敗時はCPUデコード+QSV、libx264）。終端破損時もffprobeで有効なら採用し、`faststart`はremuxで付与する。PWAには使用エンコーダも表示される。
- 再生の「全画面」は画面全体を使うシアターモード。横向きは画面を埋め、縦向きは動画全体を表示する。
- 本体のみで変換: PWAの「変換を再試行」（`POST /api/v1/recordings/<id>/retry`）。
- 録画中は別サービス/スキャンを実行しない。
- 録画は5分TSチャンクをリング（最大2GB）に書き、バッチ変換する。
- 録画終了後、`変換中`→`変換完了`でMP4が一覧に出る。サムネイル/長さ/サイズを確認。
- 変換失敗時はTSチャンクを保持して再試行する。3回失敗でメール通知。
- 熱80°Cで変換を一時停止、70°Cで再開。録画は継続する。

### 3.2 視聴

- PWAの録画一覧→再生。
- MP4のRange再生。シーク/再生位置記憶。
- ライブ/追っかけはない。

### 3.3 ダウンロード（ムーブ）

1. PWAで録画を選び「ダウンロード」。
2. チケット発行→ダウンロード開始。
3. iPhone: Safariのダウンロード完了を待つ。Filesで再生確認。
4. Windows: ブラウザのダウンロード完了を確認。VLC/Edgeで再生。
5. PWAに戻り「保存を確認」→ムーブ確定。
6. 以後、再ダウンロード不可。サーバー側は猶予後に削除。
7. 失敗/中断時は再試行。サーバー側は削除されない。

**注意**

- ダウンロード中にPWAを閉じても、Safariのダウンロードが続く場合がある。Filesで確認。
- 1.35GB/時間。モバイル回線では時間がかかる。
- 確認後にファイルが壊れていた場合、猶予内ならTT01管理メニューで「ムーブ取消」→再ダウンロード。

### 3.4 保持/削除

- MP4は2日保持、1日2時間以下、最大4時間/約5.4GB、6GBソフトリミット。
- TSは一時チャンク（最大2GBリング）で、MP4検証後に削除する。保持量には含めない。
- 空き容量が1GBを下回る場合、新規録画を開始しない。
- ムーブ確認済みは即時〜猶予後に削除。
- 未ダウンロードが上限を超えたら古い順に削除し、メール通知。
- 録画中のファイルと変換中のTSは削除しない。

### 3.5 監視

- PWAのステータス: チューナー/B-CAS/温度/空き容量/録画状態/変換進捗/最終ハートビート。
- メール: 録画完了/変換完了/失敗/容量不足/熱/カード異常。
- ログ: `/api/v1/logs`（認証必須、末尾200行）。

---

## 4. バックアップ

### 4.1 対象

| 対象 | 場所 | 頻度 |
|---|---|---|
| Room DB | アプリ専用領域 | 週1/変更時 |
| 設定 | DataStore/SharedPreferences | 週1 |
| パスワードハッシュ/salt | Room `auth` | DBに含む |
| TLS証明書/鍵/CA鍵 | アプリ専用領域 or ヘルパー | 更新時 |
| APK署名鍵 | `diag-app/keystore/` | 変更時 |
| ヘルパー設定 | Caddy/Tailscale | 変更時 |
| ログ | アプリ内リングバッファ | 障害時 |

- 録画MP4は2日保持のため、バックアップ対象外。必要ならムーブでクライアントへ。
- バックアップは暗号化したZIP等で、TT01外へ保管。
- パスワードはTT01の`auth`に保存。端末側には保存しない。復元はバックアップから。忘れた場合はTT01管理メニューで再発行する。

### 4.2 手順（例）

```powershell
# アプリのDB/設定を取得（debug build / run-as が使える場合）
adb -s 192.168.0.250:5555 shell run-as com.hakurei.zd1dvr tar cf - databases files/shared_prefs | tar xf -
```

- release buildで`run-as`が使えない場合は、アプリの「バックアップ書き出し」機能でJSONを`/sdcard/Android/data/...`へ出力し、`adb pull`する。
- 復元はアプリの「バックアップから復元」で行う。

### 4.3 復元

1. APKをインストール。
2. DB/設定を復元。
3. TLS証明書/鍵を再配置。
4. パスワードを確認（必要なら再発行）。
5. チャンネルスキャン結果を確認。
6. 10分テスト録画。

---

## 5. 障害復旧

### 5.1 症状別

| 症状 | 確認 | 対処 |
|---|---|---|
| 録画が始まらない | USB権限、B-CAS、`/tuners`、`/cards` | USB許可、カード再挿入、coaxd再起動 |
| 録画が途中で止まる | ログ、温度、空き容量、USB切断 | 熱対策、容量削除、USBハブ/ケーブル交換 |
| 音声がない | `ffprobe`、`csd-0` | 音声パススルー修正、映像のみ継続 |
| 映像がコーミング | 画質試験 | デインターレース方式変更 |
| 再生が始まらない | Range、moov、VPN | faststart、Range実装、VPN確認 |
| ダウンロードが失敗 | チケット、容量、ネットワーク | 再試行、チケット再発行 |
| ムーブ後に再生できない | ファイル破損、確認ミス | 猶予内にムーブ取消、再ダウンロード |
| ログインできない | パスワード、セッション、TLS/CA | パスワード再発行、CA信頼確認、Cookie削除 |
| PWAが開かない | TT01/ヘルパー/Tailscale | サービス再起動、VPN再接続 |
| メールが来ない | SMTP設定、ログ | 認証情報/ポート/プロバイダ確認 |
| 時刻がずれる | NTP | NTP同期、予約再スケジュール |
| 熱で停止 | 温度ログ | ファン/放熱/設置変更、閾値見直し |

### 5.2 プロセス再起動

```powershell
adb -s 192.168.0.250:5555 shell am force-stop com.hakurei.zd1dvr
adb -s 192.168.0.250:5555 shell am start -n com.hakurei.zd1dvr/.MainActivity
```

- 録画中に強制停止すると`.tmp`/TSチャンクが残る。再起動後に`.tmp`を`corrupt`として処理し、TSチャンクがあれば変換を再開する。
- coaxd/pcsc/b25はアプリが監督。手動で`kill`しない。

### 5.3 証明書更新

- 方式A: ローカルCA/サーバー証明書の期限を確認。期限前に再発行し、Ktorを再起動。CAは端末に信頼済み。
- 方式B: Tailscale Serveが自動更新。ヘルパーの`tailscale cert`状態を確認。
- 方式C: CaddyのDNS-01更新を確認。期限30日前にアラート。
- 方式D: 使わない。

### 5.4 ストレージ不足

1. PWA/管理メニューで空き容量を確認。
2. ムーブ済み/不要な録画を削除。
3. 古い未ダウンロードを削除（自動/手動）。
4. それでも不足なら、保持上限を下げる/外部バックアップへムーブ。

---

## 6. セキュリティ

### 6.1 ネットワーク

- TT01をインターネットへ直接公開しない。ポート開放しない。
- Tailscale ACLで本人端末のみ許可。
- 可能ならTT01をIoT VLANに隔離。
- セットアップ後はADBを無効化（`adb usb`/開発者オプションOFF）。

### 6.2 認証

- ローカルパスワード（12文字以上） + PBKDF2-HMAC-SHA256（30,000回、salt 16B、hash 32B）。
- セッションCookieはHttpOnly/Secure/SameSite=Lax、30日、ローテーション。
- POSTはCSRFトークン必須。
- ログイン試行制限（5回/分、5分ロックアウト）。
- パスワード変更/再発行はTT01管理メニューのみ。再発行で全セッション失効。

### 6.3 ファイル/API

- 録画ファイルはID参照。パスをAPIに出さない。
- パストラバーサル対策（`..`/絶対パス拒否）。
- ダウンロードチケットは32バイト乱数、ハッシュ保存、6時間有効、1録画/1セッション束縛。TTL内はRange再試行可。
- Rangeリクエストの`Content-Range`/`Content-Length`を厳密に。
- ログからAPDU/鍵/トークン/チケットを除去。
- B-CASのAPDUを外部送信しない。

### 6.4 端末

- Android 8.0はEOL。不要アプリを入れない。
- APK署名鍵とTLS鍵/CA鍵を安全に保管。
- パスワード忘れ/紛失時はTT01管理メニューで再発行し、全セッションを失効。
- ヘルパーを使う場合、ヘルパーもパッチ/更新する。

---

## 7. 保守スケジュール

| 頻度 | 作業 |
|---|---|
| 毎日 | 録画完了/失敗メール、空き容量、温度 |
| 週1 | ログ確認、バックアップ、ディスク整理 |
| 月1 | Tailscale/ヘルパー更新、証明書期限、ファン清掃 |
| 90日 | TLS証明書/CA期限確認、パスワード見直し |
| 随時 | チャンネル再スキャン、APK更新、設定変更 |

### 7.1 APK更新

1. 旧APKを保管（ロールバック用）。
2. 新APKをビルド。
3. `adb install -r`で更新。
4. DBマイグレーションを確認。
5. 10分テスト録画。
6. 問題があれば旧APKへ戻す（DB互換に注意）。

---

## 8. 既知の制限

- ライブ/追っかけ/HLSはない。
- 字幕/多重音声/データ放送はない。
- CMは切らない。チャプターは手動（MVP）。
- 1チューナー/1録画。
- 録画はTT01本体のみ。PWAから予約作成/録画開始はできない。
- ムーブは1回。確認後の再ダウンロードは原則不可（猶予内の取消を除く）。
- iOSのダウンロード完了はPWAから検知できない。手動確認が必要。
- Android 8.0/rootなしのため、USB権限の自動復帰はGate 1次第。
- TT01単体のリアルタイム変換はGate 1次第。不合格時はmini PC/オフライン変換。
- FirebaseはMVPでは使わない（PWA/API同一オリジンのため）。
- 録画MP4は2日/4時間/6GBで自動削除。必要なものはムーブする。TSは一時チャンクで、変換後に削除される。

---

## 9. 参照

- `docs/CECH-ZD1_TT01_DVR_Design.md` v1.5
- `docs/RECORDING_PIPELINE.md`
- `docs/TEST_PLAN.md`
- `docs/REVIEW_2026-12-13.md`
- `docs/PROGRESS.md`
