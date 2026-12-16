# 外部アクセス（既定: Tailscale VPN / 代替: Cloudflare Tunnel）

- 対象: CECH-ZD1J × DOCOMO TT01 自宅DVR
- 版: 1.2（2026-12-13）
- 前提: `server-app` がTT01の `https://node.tailcbb149.ts.net:9443` で稼働していること
- 目的: 自宅LAN/VPNの外から、既存のPWA/API/MP4 Rangeへ安全にアクセスする。

## 0. 既定はTailscale VPN + TT01単体HTTPS

本人1人・iPhone/Windows・録画MP4のRange再生という要件では、**Tailscale VPN + TT01のローカルCA HTTPS**が最も無難です。**Windowsヘルパーは不要**です。

```text
iPhone / Windows
  │ Tailscale VPN（同一tailnet）
  ▼
TT01 server-app :9443（HTTPS / ローカルCA）
```

- 追加のCloudflareアカウント、ドメイン、公開URLは不要。
- TT01をインターネットへ直接公開しない。ポート開放もしない。
- Tailscale ACLで本人端末だけ許可。
- HTTPS: `https://node.tailcbb149.ts.net:9443/`
- **8443はChromecast（Widevine）が使用中**なので9443を使う。変更前に `adb shell netstat -tln | grep LISTEN` で空きポートを確認する。
- Android非rootでは80/443をbindできないため、ポート番号は残る。
- PWA/Service Worker/Secure CookieはHTTPSで動作する。

### 0.1 証明書の作成とTT01への配布

PC（Windows）でローカルCAとサーバー証明書を作り、PKCS12だけをTT01へ置きます。

```powershell
cd C:\Users\Hakurei\Documents\ZD1

# 初回のみ。CAとサーバー証明書を作る。
.\tools\make-zd1-cert.ps1

# TT01へ配布してTLSを有効化
.\tools\enable-zd1-https.ps1 -Serial 192.168.0.250:5555 -Port 9443 -PublicUrl https://node.tailcbb149.ts.net:9443
```

- `tools\zd1-ca\server.p12` を `files/tls/server.p12` へ配置
- `tls_enabled=true`、`tls_port=9443`、`public_url=https://node.tailcbb149.ts.net:9443` を設定
- `behind_https_proxy=false`
- CA証明書: `tools\zd1-ca\zd1-ca.cer`
- アプリ内でも配布: `https://node.tailcbb149.ts.net:9443/zd1-ca.cer`（`webui/zd1-ca.cer`に同梱）
- SAN: `node.tailcbb149.ts.net`、`100.118.165.22`、`192.168.0.250`、`127.0.0.1`

### 0.2 iPhoneへCAを信頼させる（初回のみ）

1. iPhoneのSafariで `https://node.tailcbb149.ts.net:9443/zd1-ca.cer` を開く。
   - 証明書警告が出たら「詳細を表示」→「このWebサイトを表示」で続行。
   - 警告なしで落としたい場合は、Windowsヘルパー起動中に `https://s9408602.tailcbb149.ts.net/zd1-ca.cer` を使う（有効なTailscale証明書）。
2. 設定 → 一般 → VPNとデバイス管理 → ダウンロード済みプロファイル → 「ZD1 Local CA」→ インストール。
3. 設定 → 一般 → 情報 → 証明書信頼設定 → 「ZD1 Local CA」を有効化。
4. Safariで `https://node.tailcbb149.ts.net:9443/` を開く。鍵アイコンが正常ならOK。
5. 共有 → ホーム画面に追加（PWA）。

注意:

- iOSはSafariでダウンロードしたプロファイルしかインストールできない。
- CAを再生成したら、iPhoneの古いプロファイルを削除して再インストールする。
- ポート`:9443`は省略できない。
- Tailscaleが切れると外部からアクセスできない。TT01のスリープ/HDMI-CEC自動電源OFFを無効化する。

### 0.3 ポート指定なしのURL（任意・Windowsヘルパー）

ポートなしにしたい場合だけ、443を待受けできる常時稼働端末（Windows / Raspberry Pi / NAS）でTailscale Serveを終端します。

```text
https://<helper>.<tailnet>.ts.net/
  └─ Tailscale Serve :443
       └─ 127.0.0.1:18080（zd1-proxy.exe）
            └─ https://<tt01>.<tailnet>.ts.net:9443（ローカルCAを信頼）
```

```powershell
.\tools\setup-tailscale-serve.ps1 -InstallTask
```

- `zd1-proxy.exe` は `-ca tools\zd1-ca\zd1-ca.pem` でTT01のローカルCAを信頼する
- `tailscale serve --bg --https=443 http://127.0.0.1:18080`
- 状態: `.\tools\setup-tailscale-serve.ps1 -Status`
- 解除: `.\tools\setup-tailscale-serve.ps1 -Reset`

注意:

- このURLは**tailnet内だけ**。公開インターネットには出ない。
- Windowsヘルパーが起動している間だけ有効。スリープしない設定にする。
- ヘルパーが落ちると503/502。TT01が落ちても502。
- TT01単体でポートなしにすることはできない（Android非rootで80/443をbindできないため）。
- TT01管理UIの`外部公開URL`は、通常は `https://node.tailcbb149.ts.net:9443` のままでよい。ヘルパーURLを`serverUrl`にしたい場合だけ `https://s9408602.tailcbb149.ts.net` に変更する。

**Cloudflare Tunnel + Accessは、VPNアプリなしの公開URLが必要な場合だけの代替**です。以下はその手順です。

## 1. 代替: Cloudflare Tunnel + Access

Cloudflare Tunnelを常時稼働ヘルパー（Windows PC / Raspberry Pi / NAS）で動かし、Cloudflare Accessで本人だけに制限する方式です。

```text
iPhone / Windows
  │ HTTPS  https://example.com
  ▼
Cloudflare Access（メールOTP等で本人確認）
  ▼
Cloudflare Edge
  ▲  outbound only（ポート開放なし）
  │  Cloudflare Tunnel (cloudflared)
ヘルパーPC / Pi / NAS
  │ HTTP  http://192.168.0.250:8080
  ▼
TT01 Androidサーバー（server-app）
```

- TT01のルーターにポート開放は不要。
- TT01を直接インターネットへ公開しない。
- Cloudflare Accessで許可した本人だけが到達できる。
- アプリ側のパスワード認証とCSRFはそのまま維持する（多層防御）。

### TT01上でcloudflaredを動かさない理由

TT01（Android 8.0）でも `cloudflared-linux-armhf` 自体は起動しますが、Androidには `/etc/resolv.conf` がなく、GoのDNSリゾルバが `[::1]:53` を見て失敗します（実機で確認済み）。

```text
failed to request quick Tunnel: ... lookup api.trycloudflare.com on [::1]:53: connection refused
```

そのため、DNSが正常な**常時稼働ヘルパー**でTunnelを終端します。TT01はLAN内HTTPのままです。

## 2. 必要なもの

| 品目 | 内容 |
|---|---|
| Cloudflareアカウント | 無料枠で可 |
| Cloudflareに追加済みの**ルートドメイン（apex）** | 例: `example.com`。`dvr.example.com` のようなサブドメインは指定しない |
| 常時稼働ヘルパー | Windows PC、Raspberry Pi、NASなど |
| Cloudflare Tunnel | `cloudflared` |
| Cloudflare Access | Zero TrustのApplication/Policy |
| TT01 | `server-app` 稼働中 |

**重要**: 指定するのはCloudflareのゾーン（ルートドメイン）そのものです。`dvr.example.com` や `www.example.com` ではなく `example.com` を使います。ルートドメインを既存サイトで使っている場合、TunnelのDNSルーティングが既存レコードを上書きするため、DVR専用のルートドメイン（例: `zd1dvr.com`）をCloudflareに追加して使ってください。

ドメインがない場合、`*.trycloudflare.com` のQuick Tunnelで一時的に試せますが、**Accessなし・URLが再起動で変わる**ため常用しないでください。メールOTP制限（`-AllowedMail`）を併用してください。

## 3. セットアップ（Windowsヘルパー）

### 3.1 初回ログインとTunnel作成

```powershell
cd C:\Users\Hakurei\Documents\ZD1
.\tools\setup-cloudflare-tunnel.ps1
```

- ブラウザが開くので、Cloudflareにログイン。
- **ルートドメイン**（例: `example.com`。サブドメイン不可）を入力。
- Tunnel `zd1-tt01` を作成し、ルートドメインへDNS CNAMEをルーティング。
- Tunnelトークンを `tools\cloudflared\tunnel-token.txt` に保存。
- 既存サイトのルートドメインを使う場合は、先にDVR専用のルートドメインを用意する。

### 3.2 常時起動

今すぐ起動:

```powershell
.\tools\cloudflared-helper.ps1
```

ログオン時の自動起動タスクを登録:

```powershell
.\tools\cloudflared-helper.ps1 -InstallTask
```

状態確認 / 停止:

```powershell
.\tools\cloudflared-helper.ps1 -Status
.\tools\cloudflared-helper.ps1 -Stop
```

### 3.3 一時Quick Tunnel（テスト用）

```powershell
# Accessなし（URLを知っている人がログイン画面に到達可能）
.\tools\cloudflared-helper.ps1 -Quick

# メールOTP制限付き（CloudflareのQuick Tunnel保護）
.\tools\cloudflared-helper.ps1 -Quick -AllowedMail you@example.com
```

表示された `https://....trycloudflare.com` をTT01の `外部アクセス設定` に入れて動作確認できます。URLは再起動で変わるため常用しないでください。

### 3.4 Linuxヘルパーの例

```bash
# Raspberry Pi / NAS
cloudflared tunnel login
cloudflared tunnel create zd1-tt01
cloudflared tunnel route dns zd1-tt01 example.com
cloudflared tunnel token zd1-tt01 > tunnel-token.txt
cloudflared tunnel run --token-file tunnel-token.txt
```

systemd例:

```ini
[Unit]
Description=ZD1 Cloudflare Tunnel
After=network-online.target

[Service]
Type=simple
User=zd1
ExecStart=/usr/local/bin/cloudflared tunnel run --token-file /home/zd1/tunnel-token.txt
Restart=always
RestartSec=5

[Install]
WantedBy=multi-user.target
```

## 4. Cloudflare Access

Cloudflare Zero Trust → **Access → Applications → Add an application → Self-hosted**。

- Application name: `ZD1 DVR`
- Session duration: 24 hours（好みで）
- Application domain: `example.com`
- Policy:
  - Action: Allow
  - Include: **Emails** = 本人のメールアドレス
- 必要なら `One-time PIN` を有効化（メールOTP）。
- 追加のDenyポリシーは不要（Allowに一致しないものは拒否）。

これで、`https://example.com` へアクセスするとCloudflareのログイン/OTP画面が出て、本人だけがTT01へ到達します。

> Accessを設定しても、アプリ側パスワードは残してください。Cloudflareアカウント侵害・Access設定ミス・LAN内からの直接アクセスへの保険になります。

## 5. TT01側の設定

### 5.1 Tailscale（既定）

TT01の管理UI → `HTTPS/TLS設定`でPKCS12を有効化し、公開ホスト名を`node.tailcbb149.ts.net`にします。`外部アクセス設定`の公開URLは`https://node.tailcbb149.ts.net:9443`、**HTTPSプロキシの背後はチェックしません**（TT01自身がTLS終端するため）。PKCS12は`tools\make-zd1-cert.ps1`と`tools\enable-zd1-https.ps1`で作成・配布できます。

`外部アクセス設定`の公開URLは空欄でも起動しますが、`serverUrl`が正しくならないため、通常は`https://node.tailcbb149.ts.net:9443`を入れてください。この設定はCloudflare等のリバースプロキシを使う場合にも共用します。

### 5.2 Cloudflare Tunnel（代替）

TT01の管理UI → `外部アクセス設定`:

- 外部公開URL: `https://example.com`
- `Cloudflare Tunnel等のHTTPSプロキシの背後` をチェック

チェックすると:

- ログインのレート制限/ログに `CF-Connecting-IP` を使う
- 管理UI/APIの `serverUrl` が公開URLになる

Cookieの`Secure`は、`X-Forwarded-Proto: https`を送るプロキシ（Tailscale Serve/Cloudflare）では自動で付きます。TT01へ直接HTTPでアクセスした場合は付かないため、直接HTTPでもログインできます。

LAN内からHTTPで直接開く場合、`Secure` Cookieは送信されないため、その場合はチェックを外してLAN用として使うか、HTTPS側だけを使ってください。

## 6. 動作確認

1. ヘルパーでTunnelが動いている。
2. `https://example.com/healthz` が `{"ok":true}`。
3. `https://example.com/` でPWAが開く。
4. Cloudflare Accessのログイン/OTPが出る。
5. アプリのパスワードでログイン。
6. 録画一覧、再生（Range）、ダウンロード、チャプターを確認。
7. スマホのWi-Fiを切り、モバイル回線（VPNなし）で同じURLへアクセス。
8. VPN外/VPN内、Access許可/拒否を確認。

```powershell
curl.exe -i https://example.com/healthz
curl.exe -I -H "Range: bytes=0-99" https://example.com/api/v1/recordings/<id>/stream
```

## 7. セキュリティ

- ルーターのポート開放、UPnP、DMZは使わない。
- TT01を直接インターネットへ置かない。
- Cloudflare AccessのAllowを本人メールだけにする。
- アプリパスワードは12文字以上、初期値から変更する。
- Tunnelトークンは `tools/cloudflared/tunnel-token.txt` 等、権限を絞った場所に置く。Gitやチャットに貼らない。
- Cloudflare Accessの監査ログを確認する。
- 不審なAccessログインがあったら、Tunnelトークンをローテーションする。
- `cloudflared` は最新版に更新する。
- 共有リンク機能は作らない（設計どおり本人専用）。

## 8. 制限・注意

- ヘルパーが停止すると外部からアクセスできない。
- Quick TunnelはAccessなし・URL変動・可用性保証なし。常用しない。
- Cloudflare無料プランでも大容量ダウンロード（1時間約1.35GB）は、回線・Cloudflare・モバイル側の制限を受ける。必要ならMVNOの容量に注意。
- Cloudflare TunnelはHTTP/HTTPSを中継する。HLS/ライブは実装していないため、MP4 Rangeのみ。
- リアルタイム視聴は対象外（設計A2）。
- Cloudflare AccessのJWTをアプリ内で再検証はしていない。AccessはEdgeで強制し、アプリはパスワードで守る。より厳密にする場合は `Cf-Access-Jwt-Assertion` のJWKS検証を追加する。
- Cloudflareの仕様/無料枠は変わる可能性がある。最新のCloudflare Zero Trustドキュメントを確認する。

## 9. トラブルシュート

| 症状 | 確認 |
|---|---|
| 502 Bad Gateway | TT01の `server-app` が停止、`http://192.168.0.250:8080/healthz` がLAN内で開くか |
| 1033 Tunnel error | ヘルパーの `cloudflared` が停止。`-Status`、ログ `tools/cloudflared/cloudflared.err.log` |
| Access画面が出ない | Access Applicationのdomain設定、DNSルーティング |
| Accessは出るが403 | Allowポリシーのメール、One-time PIN設定 |
| ログイン後にすぐログアウト | `HTTPSプロキシの背後` のチェック、CookieのSecure、ブラウザのCookie削除 |
| 動画が途中で止まる | 回線、Cloudflare/モバイルの制限、ヘルパーのCPU/メモリ |
| ダウンロードがタイムアウト | Cloudflareのタイムアウト、回線速度、Range再試行 |
| DNSが引けない | CloudflareのDNS CNAME、`cloudflared tunnel route dns` の再実行 |

## 10. 参照

- `server-app/README.md`
- `docs/OPERATIONS.md`
- `docs/CECH-ZD1_TT01_DVR_Design.md` §8
- Cloudflare Zero Trust: Cloudflare Tunnel / Access
