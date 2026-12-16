# ZD1 Diagnostic APK

CECH-ZD1J（torne）を DOCOMO TT01（Android TV 8.0）で使うための、Gate 0 確認用APKです。

- USBデバイス `054c:04b2` の認識
- USB権限の状態、`openDevice`、`claimInterface`
- MediaCodec の `video/mpeg2` デコーダ / `video/avc` エンコーダ
- H.264 720p 3Mbps の簡易エンコードテスト
- `/data` と外部ストレージの空き容量・書き込み可否
- rootの有無
- 端末情報、ABI、IPアドレス
- `coaxd` をAndroid上で起動し、USBのfdを渡して `/tuners`・`/cards` を確認
- UHF 27ch（557.142857MHz）で5秒TSを取得し、`sample_capture.ts` に保存

`coaxd` は Till0196/coax を Android/armv7 向けにビルドした同梱バイナリです。USBはAndroid USB Host APIで開き、`LocalSocket` の SCM_RIGHTS で `coaxd` に渡します。B-CASの復号（MULTI2）は `B25 decrypt capture` で診断できます。まずチューナーとカードスロットに到達できるかを確認します。

## ビルド

Android Studioは不要です。JDKとAndroid SDKだけでビルドします。

```powershell
cd C:\Users\Hakurei\Documents\ZD1\diag-app
.\build.ps1
```

APK:

```text
C:\Users\Hakurei\Documents\ZD1\diag-app\out\zd1-diag.apk
```

## インストール

**重要**: `adb install` をデバイス指定なしで実行しないでください。Xperiaなど別端末に誤射する可能性があります。このプロジェクトの `-Install` は、`adb devices -l` から `model:TT01` の端末だけを選び、それ以外にはインストールしません。

TT01がADBで接続されている場合:

```powershell
.\build.ps1 -Install
```

TT01を明示する場合:

```powershell
.\build.ps1 -Install -Serial 192.168.0.250:5555
```

署名が変わって `INSTALL_FAILED_UPDATE_INCOMPATIBLE` になった場合（TT01だけをアンインストールして入れ直す）:

```powershell
.\build.ps1 -Install -Uninstall -Serial 192.168.0.250:5555
```

手動で行う場合も、必ず `-s` でTT01を指定してください。

```powershell
adb -s 192.168.0.250:5555 install -r .\out\zd1-diag.apk
adb -s 192.168.0.250:5555 shell am start -n com.hakurei.zd1diag/.MainActivity
```

## coaxdテスト

1. アプリを開く。
2. 必要なら `Request USB permission` を押して許可する。
3. `Start coaxd + pass USB` を押す。
4. 数十秒待つ。結果に `coaxd started`、`attach: {"ok":true...}`、`tuners: ...`、`cards: ...`、`APDU: ...` が出るか確認する。
5. 追加確認は `Query coaxd` を押す。
6. 診断テスト終了時に自動でレポートが保存されます。`Save report` でも保存できます。

取得:

```powershell
adb pull /sdcard/Android/data/com.hakurei.zd1diag/files/zd1-diag.txt
adb pull /sdcard/Android/data/com.hakurei.zd1diag/files/sample_capture.ts
```

`sample_capture.ts` は5秒分のTSです。この環境では **ch21 (521.142857MHz)** と **ch22 (527.142857MHz)** がロックし、ch27はロックしませんでした。アプリはch21→ch22→ch27の順に試します。別の地域では、受信チャンネルを教えてください。

### Gate 0の実測結果（2026-12-12）

- USB `054c:04b2` 認識、権限、openDevice、claimInterface: PASS
- `coaxd 0.1.5` をAndroid上で起動、USB fd handover: PASS
- チューナー open/probe: PASS
- ch21/ch22 ロック、5秒TS取得 約10.97MB（10,972,996 bytes）: PASS
- B-CASカード `present=true`、APDU `90 30 00 00 00` → `90 00`、ATR取得: PASS
- `coax pcsc` + WinSCard shim + `b25` で実カードからクリアTSへデコード: PASS（13.36MB/s）
- B25出力のPSI衛生（先頭PAT、PMT CA記述子除去、CRC再計算）: PASS（153 PMT）
- クリアTSのMPEG-2 1440x1080 実デコード: PASS（281フレーム / 4.81秒、58.38fps）
- 合成TSのMPEG-2 1440x1080 実デコード 1197フレーム / 20.3秒: PASS
- H.264 720p 3Mbps エンコード 約86fps: PASS
- 内蔵空き 9.0GB、rootなし: 確認済み
- 未確認: リアルタイムパイプライン、再起動後のUSB権限復帰、24時間稼働

## B25デコードテスト

`B25 decrypt capture` は、`coax pcsc` と同梱の `b25` を使って `sample_capture.ts` をクリアTSへ変換します。変換後、先頭PATから開始し、PMTのCA記述子を除去してCRCを再計算した `sample_clear.ts` を作ります。

1. `Request USB permission` → 許可
2. `Start coaxd + pass USB` → 完了
3. `B25 decrypt capture` を押す
4. 成功すると `sample_clear_b25.ts` ができ、サニタイズ後に `sample_clear.ts` へ出力されます
5. `Decode sample_clear.ts` で実デコードを確認

失敗時は `b25-error.log` と `coax-pcsc.log` を確認してください。

```powershell
adb -s 192.168.0.250:5555 pull /sdcard/Android/data/com.hakurei.zd1diag/files/b25-error.log
adb -s 192.168.0.250:5555 pull /sdcard/Android/data/com.hakurei.zd1diag/files/coax-pcsc.log
```

`b25` は libaribb25 の `b_cas_card` を、`coax pcsc` のPC/SCソケットに接続する小さなWinSCard shimで動かしています。カードAPDUは `coaxd` → `coax pcsc` → `b25` の経路です。

## MPEG-2デコードテスト

WindowsのTVTest（B25.tvcasで復号済み）で30秒程度のクリアなTSを録画し、次の場所に置いてください。

```powershell
adb push sample_clear.ts /sdcard/Android/data/com.hakurei.zd1diag/files/sample_clear.ts
```

アプリの `Decode sample_clear.ts` を押すと、MediaExtractor + MediaCodecで実デコードします。結果に `decodedFrames` と `fps` が出ます。1440x1080iの実デコードが通るかがGate 0の重要項目です。

logcat:

```powershell
adb logcat -s ZD1DIAG
```

## 結果の取得（基本診断）

アプリ内の `Save report` を押すと、次のファイルに保存されます。

```text
/sdcard/Android/data/com.hakurei.zd1diag/files/zd1-diag.txt
```

## 判定の目安

- `TARGET FOUND ... permission=true`
- `openDevice OK`
- `claimInterface(0, force=true)=true`
- `mpeg2_decoder_count` が 1 以上
- `avc_encoder_count` が 1 以上
- `H.264 test ... PASS`（ByteBuffer入力。SurfaceのみのエンコーダではFAILすることがあります）
- `/data free` が数GB以上
- `su exit=0` ならrootあり。`su: not found` ならrootなし。
- `coaxd started`、`attach: {"ok":true...}`、`tuners` に `cech-zd1j`、`cards` に `MB86H47A`
- `stream bytes=` が 0 より大きい

## b25の再ビルド

PC/SC経由のB25デコーダを作り直す場合:

```powershell
cd C:\Users\Hakurei\Documents\ZD1
.\native\build-b25.ps1
Copy-Item .\third_party\b25-armv7 .\diag-app\bin\armeabi-v7a\libb25.so -Force
```

`native/winscard_coax.c` が、libaribb25 の `SCard*` 呼び出しを `coax pcsc` のUnixソケットへ橋渡しします。`third_party/libaribb25-master` のソースと `native/include` の最小WinSCardヘッダを使います。

## coaxdの再ビルド

同梱の `libcoaxd.so` を作り直す場合:

```powershell
cd C:\Users\Hakurei\Documents\ZD1
.\tools\build-coaxd.ps1
```

Go 1.27.5 を `third_party/go` に置いています。`GOOS=linux GOARCH=arm GOARM=7 CGO_ENABLED=0` でビルドした静的バイナリです。Android上ではLinux/armバイナリとして実行します。

## ライセンス

- `coax` / `coaxd`: `third_party/coax-main` のライセンスに従います（Apache-2.0 / GPL-2.0）。`coaxd` はGPL-2.0-onlyのファイルを含みます。個人利用の範囲で同梱しています。再配布する場合はソース提供などのGPL条件を確認してください。
- この診断APKは個人利用の確認用です。

## 注意

- `claimInterface(force=true)` はカーネルドライバを外すことがあります。チューナーを他のアプリが使用中でないことを確認してください。
- H.264テストは診断用です。ハードウェアエンコーダがSurface入力を要求する場合、ByteBufferテストはFAILします。その場合はMediaCodecの一覧と `Codec Info` の結果を併用してください。
- このAPKは個人利用の診断用です。録画・予約・配信機能は含みません。B25復号は診断用です。

## AndroidサーバーAPK（ZD1 DVR）

`server-app/out/zd1-dvr.apk` は、TT01側の常駐録画サーバーです。Foreground Service、Ktor相当のHTTP API、PWA配信、パスワード認証、coaxd/b25録画、5分TSチャンク、バッチMP4変換、EIT番組表と予約、ムーブ、チャプター、SMTP通知、任意のHTTPSを含みます。

```powershell
cd C:\Users\Hakurei\Documents\ZD1
.\server-app\build.ps1 -Install -Serial 192.168.0.250:5555
```

詳細・初期設定・API・TLS・現時点の割り切り: `server-app/README.md`

## ベンチAPK

`bench-app/out/zd1-bench.apk` は、デコード/GL/H.264エンコード/MP4 muxの実時間性能を測るAPKです。

```powershell
cd C:\Users\Hakurei\Documents\ZD1\bench-app
.\build.ps1 -Install -Serial 192.168.0.250:5555
```

詳細と実測結果は `bench-app/README.md` を参照してください。

**2026-12-13 Gate 1結果**: TT01単体の実時間720p30/1.2xはNo-Go（最良ByteBuffer1.120x）。ただし**バッチ方式（5分TSチャンク、TT01内蔵、1番組60分）を採用**し、夜間/逐次変換で成立させる。受入は「60分録画 + 90分以内の変換、ピーク6.5GB未満、MP4再生、TS削除」。詳細は `docs/ADR.md` ADR-016。

## ドキュメント

- 設計書 v1.6: `docs/CECH-ZD1_TT01_DVR_Design.md`
- AndroidサーバーAPK: `server-app/README.md`
- 外部アクセス（既定: Tailscale VPN、代替: Cloudflare Tunnel + Access）: `server-app/README.md` §5.5 / `docs/EXTERNAL_ACCESS.md`
- ベンチAPK: `bench-app/README.md`
- 設計レビュー: `docs/REVIEW_2026-12-13.md`
- 録画パイプライン詳細: `docs/RECORDING_PIPELINE.md`
- Gate 1 受入試験: `docs/TEST_PLAN.md`
- 運用・保守: `docs/OPERATIONS.md`
- 字幕の技術メモ: `docs/SUBTITLES.md`
- 設計判断記録（ADR）: `docs/ADR.md`
- 進捗記録: `docs/PROGRESS.md`
- 要件Q&A: `QandA.md`
