# CECH-ZD1J × DOCOMO TT01 自宅DVR 進捗記録

- 記録日: 2026-12-12
- 対象: Sony CECH-ZD1J（torne USB地デジチューナー） + DOCOMO TT01（Android TV 8.0）
- 状態: **Gate 1の性能検証完了。実時間1.2xはNo-Go。バッチ方式（5分TSチャンク、TT01内蔵、1番組60分）を採用**。
- 設計書: `docs/CECH-ZD1_TT01_DVR_Design.md` v1.5

---

## 0. 2026-12-13 設計レビュー

- `docs/CECH-ZD1_TT01_DVR_Design.md` v1.0 をレビューし、`docs/REVIEW_2026-12-13.md` に記録した。
- 設計書を v1.1 へ更新した。主な修正:
  - PWA/APIを同一オリジンに変更（Firebase Hosting/Auth/FirestoreはMVP外）。
  - ムーブをユーザー確認の2段階に変更。
  - A5を「2日/1日2時間以下/最大4時間/6GB」に修正。
  - Media3 TsExtractor、720p30、手動チャプターを採用。
  - Gate 1をPhase 1の最初に置き、Go/No-Goを明記。
- 追加文書:
  - `docs/RECORDING_PIPELINE.md`
  - `docs/TEST_PLAN.md`
  - `docs/OPERATIONS.md`
  - `docs/ADR.md`

### 2026-12-13 追記（v1.2）

- ユーザー判断: 認証はパスキーではなく**通常のパスワード**にする。
- 設計書をv1.2へ更新:
  - 認証: WebAuthnパスキー → ローカルパスワード（PBKDF2-HMAC-SHA256）+ HttpOnlyセッション。
  - TLS: TT01の**ローカルCA証明書**を既定。TailscaleアプリはVPN/MagicDNSのみ。
  - ヘルパー/独自ドメインCaddyは代替。自己署名（CA未インストール）は非推奨。
  - ADR-003をADR-013で置き換え。ADR-002をv1.2更新。
- テスト計画のG1-17/18をパスキーからパスワード/CA信頼に変更。

### 最大のリスク（2026-12-13 ベンチ更新）

`bench-app` の実測で、次のことが分かった。

- デコード単体（ヘッドレス）: **2.4x**。Gate 0の0.97xはSurfaceViewのvsync律速だった。
- 実時間720p30: **0.93x / 出力18.05fps / ドロップ231**。FAIL。
- エンコーダ単体（Surface入力）: **20.4fps**。720p30でも540p30でも同じ102フレーム/5秒。FAIL。
- 診断APKのByteBuffer入力エンコーダは**85.94fps**。エンコーダ本体には余裕がある。
- ByteBuffer実時間720p30（60s連続）: **0.969x、出力29.24fps（壁）/30.18fps（コンテンツ）、ドロップ0、入力58.48fps**。1.0x未満。
- ByteBuffer容量720p30: **1.120x、出力33.82fps、ドロップ0、YUVスケール1.97ms/frame、エンコード0.78ms/frame、入力67.63fps**。1.2x未満。
- デコーダチューニング（`KEY_OPERATING_RATE`、入力8、出力待ち0us）: **67.30fps**で改善なし。
- `glReadPixels`ハイブリッド: 720p **28.08ms/frame**、540p **22.47ms/frame**。出力18.29/21.44fps。FAIL。
- ImageReaderハイブリッド: 720p **17.53fps**、540p **23.70fps**。RGBA→NV12が10.04/5.91ms。FAIL。

**結論**: Surface入力パスを避けるとエンコーダは速い（0.78〜0.80ms/frame）。NEONスケーラも1.97ms/frame。しかし**デコーダのByteBuffer出力が67.6fpsで頭打ち**で、容量1.120x、実時間0.969x。`glReadPixels`の同期readbackは28ms、ImageReaderでも720p17.5fps/540p23.7fpsで、**TT01単体の実時間720p30・1.2xはNo-Go**。これを受けて**バッチ方式（5分TSチャンク、TT01内蔵、1番組60分）を採用**（§13、ADR-016）。1.12x容量で夜間/逐次変換し、60分番組を90分以内にMP4化する。

詳細は `bench-app/README.md` と §12。

---

## 1. 結論

TT01ネイティブ構成で、次の一連の処理が実機で動作した。

```text
CECH-ZD1J
  │ USB 054c:04b2
  ▼
Android USB Host API
  │ UsbDeviceConnection.getFileDescriptor()
  │ LocalSocket.setFileDescriptorsForSend() → coaxd --usb-socket
  ▼
coaxd 0.1.5（armv7静的バイナリ）
  │ HTTP 127.0.0.1:40772
  │  /tuners /stream /cards
  ├──────────────────────────────┐
  ▼                              ▼
coax pcsc（armv7）              B-CASカード
  │ pcscd.comm                   （CECH-ZD1J内蔵スロット）
  ▼
b25（libaribb25 + WinSCard shim）
  │ クリアTS
  ▼
TsSanitizer（Kotlin）
  │ 先頭PAT、PMT CA記述子除去、CRC32再計算
  ▼
MediaExtractor / MediaCodec
  │ MPEG-2 1440x1080 デコード
  ▼
MediaCodec H.264 720p 3Mbps（テスト）
```

確認できたこと:

- TT01（rootなし）でCECH-ZD1JのUSBデータを取得できる。
- `coaxd`をAndroid上で実行し、USBのfdをSCM_RIGHTSで渡せる。
- B-CASカードのATR/APDUを取得できる。
- `coax pcsc` + 最小WinSCard shim + `libaribb25`で、実カードからスクランブル解除できる。
- B25出力をPSIサニタイズすると、MediaExtractorが`video/mpeg2`として認識する。
- MPEG-2 1440x1080をハードウェアデコードできる。
- H.264 720p 3Mbpsをハードウェアエンコードできる（約86fps）。

未確認:

- リアルタイムのストリームパイプライン通し。
- 再起動後のUSB権限自動復帰。
- 24時間連続稼働・熱throttling。
- EPG/予約、HLS/MP4保存、Firebase、PWA。

---

## 2. 実機環境

| 項目 | 値 |
|---|---|
| 端末 | HUAWEI TT01（DOCOMOテレビターミナル） |
| OS | Android TV 8.0.0 / SDK 26 |
| ABI | `armeabi-v7a`, `armeabi` |
| CPU | 4コア（実機1.2GHz上限） |
| RAM | 2.81GB（空き1.5〜1.8GB程度） |
| 内蔵ストレージ | 11.82GB total / 空き9.0〜9.2GB |
| root | なし（`su: not found` / Permission denied） |
| ネットワーク | Wi-Fi `192.168.0.250` |
| USB | CECH-ZD1J `054c:04b2`、permission=true |
| B-CAS | 赤カード、CECH-ZD1J内蔵スロット |
| 外部USBストレージ | `/storage` は read=false/write=false。使用しない |

TT01はスリープするとWi-Fi ADBが切れる。24時間稼働には「スリープにしない」、HDMI-CECの自動電源OFF無効化、可能なら有線LANが必要。

---

## 3. 実装したもの

### 3.1 Android診断アプリ `diag-app`

- 端末情報、root、USB、コーデック、ストレージ、ネットワークの診断。
- CECH-ZD1JのUSB権限取得、`openDevice`、`claimInterface`。
- `coaxd`を`nativeLibraryDir`から起動。
- USBのfdを`LocalSocket`で`coaxd --usb-socket`へ渡す。
- `coaxd`の`/tuners?open=1`、`/cards`、`/stream`をHTTPで取得。
- B-CASカードのprobeとAPDU（`90 30 00 00 00`）。
- ch21→ch22→ch27の順で5秒TSを取得し、`sample_capture.ts`へ保存。
- `coax pcsc`を起動し、`b25`で`sample_capture.ts`をクリアTSへ変換。
- B25出力を`TsSanitizer`でPMTサニタイズし、`sample_clear.ts`へ出力。
- MediaExtractor + MediaCodecでMPEG-2実デコード。
- MediaCodecでH.264 720p 3Mbpsの簡易エンコードテスト。
- 横向き固定、診断終了時にレポートを自動保存。

### 3.2 ネイティブヘルパー

| ファイル | 内容 |
|---|---|
| `diag-app/bin/armeabi-v7a/libcoaxd.so` | `coaxd 0.1.5`（Android/armv7、Linux静的） |
| `diag-app/bin/armeabi-v7a/libcoax.so` | `coax`クライアント（`coax pcsc`用） |
| `diag-app/bin/armeabi-v7a/libb25.so` | `libaribb25` + `winscard_coax` |
| `native/winscard_coax.c` | `coax pcsc`ソケットへ接続する最小WinSCard実装 |
| `native/include/winscard.h` | `SCard*`型・定数の最小ヘッダ |
| `native/include/wintypes.h` | 型ヘッダ |
| `native/build-b25.ps1` | NDKで`b25`をビルド |
| `tools/build-coaxd.ps1` | Goで`coaxd`をビルド |
| `tools/build-coaxd.ps1` | `coaxd`の再ビルド用 |

`winscard_coax.c`は、`libaribb25`が必要とする次の6関数だけを実装している。

- `SCardEstablishContext`
- `SCardReleaseContext`
- `SCardListReaders`
- `SCardConnect`
- `SCardTransmit`
- `SCardDisconnect`

`coax pcsc`のpcsc-liteクライアントプロトコル（version 4.6、`cmdVersion`、`cmdEstablishContext`、`cmdGetReadersState`、`cmdConnect`、`cmdTransmit`、`cmdDisconnect`、`cmdReleaseContext`）を話す。

### 3.3 `TsSanitizer`（Kotlin）

B25のクリアTSをMediaExtractorが読める形にする。

- ファイル先頭の最初のPAT（PID 0、table_id 0x00）を探し、そこから出力を開始。
- 各PMT（table_id 0x02）のprogram_infoとES_infoからCA記述子（tag 0x09）を除去。
- `program_info_length` / `ES_info_length`を再計算（上位4bitは0xF0）。
- PMTのsection_lengthを再計算。
- MPEG-2 CRC32（多項式0x04C11DB7、初期値0xFFFFFFFF）でCRCを再計算。
- 変更したPMTをTSパケットへ再配置し、残りを0xFFで埋める。

これをしない場合、B25で復号してもPMTにCA記述子が残り、MediaExtractorが`video/scrambled`として拒否する。

### 3.4 ビルド環境

| ツール | バージョン/パス |
|---|---|
| JDK | JBR 21.0.11（`C:\Users\Hakurei\.jdks\jbr-21.0.11`） |
| Android SDK | `C:\Users\Hakurei\AppData\Local\Android\Sdk` |
| platform | `android-34` |
| build-tools | `36.0.0` |
| NDK | r27d（`third_party/android-ndk-r27d`） |
| Go | 1.27.5（`third_party/go`） |
| libaribb25 | 0.2.10（`third_party/libaribb25-master`） |
| coax | `third_party/coax-main` |
| FFmpeg | 9.1（`third_party/ffmpeg`、検証用） |
| adb | `C:\Users\Hakurei\AppData\Local\Android\Sdk\platform-tools\adb.exe` |

Android Studioは不使用。`aapt` / `javac` / `d8` / `zipalign` / `apksigner`を直接使うビルド。

---

## 4. 検証結果

### 4.1 端末 / root / USB

| 項目 | 結果 |
|---|---|
| `model=TT01` | 確認 |
| Android 8.0.0 / SDK 26 | 確認 |
| `abi=[armeabi-v7a, armeabi]` | 確認 |
| 4コア / RAM 2.81GB | 確認 |
| root | `su: not found` / Permission denied |
| USB VID:PID | `054c:04b2` |
| manufacturer / product | `Sony` / `CECH-ZD1 J` |
| permission | true（「このUSBデバイスにデフォルトで使用する」をチェック） |
| `openDevice` | OK |
| `claimInterface(0, force=true)` | true |

USBエンドポイント:

```text
iface[0] id=0 alt=0 class=255/0/0 endpoints=4
  ep[0] addr=0x81 dir=IN  type=2 bulk      maxPacket=512
  ep[1] addr=0x02 dir=OUT type=2 bulk      maxPacket=512
  ep[2] addr=0x83 dir=IN  type=3 interrupt maxPacket=64
  ep[3] addr=0x84 dir=IN  type=2 bulk      maxPacket=512
```

### 4.2 `coaxd` / USB fd handover

```text
coaxd started;
usb=/data/user/0/com.hakurei.zd1diag/files/coaxd/usb.sock
http=127.0.0.1:40772 alive=true

attach: {"ok":true,"location":"android:054c:04b2"}
```

`/tuners?open=1`:

```json
{
  "backend": "cech-zd1j",
  "description": "Sony CECH-ZD1 J (MB86H47A + DiB8096)",
  "open": true,
  "probed": true,
  "tuners": [
    {
      "id": "cech-zd1j:uandroid-054c-04b2:0",
      "name": "DiB8096",
      "deliveries": ["ISDB-T"],
      "leased": false
    }
  ]
}
```

### 4.3 チャンネル受信

| ch | 周波数 | locked | strength |
|---|---:|---|---:|
| 20 | 515,142,857 Hz | false | -55.342 dBm |
| 21 | 521,142,857 Hz | **true** | **-46.213 dBm** |
| 22 | 527,142,857 Hz | **true** | **-46.267 dBm** |
| 23 | 533,142,857 Hz | false | -73.879 dBm |
| 24 | 539,142,857 Hz | false | -74.742 dBm |
| 25 | 545,142,857 Hz | false | -75.871 dBm |
| 26 | 551,142,857 Hz | false | -78.026 dBm |
| 27 | 557,142,857 Hz | false | -79.091 dBm |

主にch21でTSを取得。ch27はこの環境では受信できない。

### 4.4 TS取得

- 5秒で **10,972,996 bytes**（約2.19MB/s）。
- 先頭バイト `0x47`、TS同期を確認。
- `sample_capture.ts`として保存。
- `coaxd /stream?system=ISDBT&freq=521142857&for=5` を使用。
- 生TSには複数プログラムが含まれる（例: 3088, 3089, 3090, 3472）。3472は320x180の1seg。

### 4.5 B-CASカード

`/cards`:

```json
{
  "id": "Sony CECH-ZD1 J Smart Card Reader (ID: 6F456DC0541C4EBF)",
  "present": true
}
```

APDU:

```text
ATR: 3B F0 12 00 FF 91 81 B1 7C 45 1F 03 99
command: 90 30 00 00 00
response: 00 39 00 00 21 00 00 05 00 07 78 34 92 35 01 50 36 31 04 66 4B 17 EA 5C 32 DF 9C F5 C4 C3 6C 1B EC 99 39 21 68 9D 4B B7 B7 4E 40 84 0D 2E 7D 98 FE 27 19 99 19 69 09 11 01 02 01 90 00
status: 90 00
```

### 4.6 `coax pcsc`

```text
serving PC/SC on /data/user/0/com.hakurei.zd1diag/files/coaxd/pcscd.comm
point clients at it with PCSCLITE_CSOCK_NAME=/data/user/0/com.hakurei.zd1diag/files/coaxd/pcscd.comm
```

`coax pcsc`は、`coaxd`のカードをpcsc-liteクライアントプロトコルで提供する。`b25`はこのソケットに接続する。

### 4.7 B25デコード

`coax pcsc` + `b25` + 実B-CASカード:

```text
PC/SC socket ready
B25 exit=0
inputBytes=10972996 outputBytes=10972996
processing: finish  [ 13.36 MB/sec]
no EMM receiving request
```

確認:

- B25出力は入力とサイズ同一。
- 出力TSパケットの`transport_scrambling_control`が0になっている。
- 出力ペイロードが入力と異なる。
- カードAPDUが実際に使われている。
- 生のB25出力にはPMTのCA記述子が残る。
- `no EMM receiving request`（この放送ではEMM処理要求なし）。

### 4.8 B25出力のPSIサニタイズ

```text
sanitized: startOffset=13348 patchedPMTs=153 outputBytes=10959648
```

- 先頭PATから出力。
- 153個のPMTを修正。
- CA記述子を除去し、CRC32を再計算。
- `sample_clear.ts`として保存。

### 4.9 MPEG-2実デコード

サニタイズ後のクリアTS:

```text
track[0]=audio/mp4a-latm {sample-rate=48000, is-adts=1, profile=2, channel-count=2}
track[1]=video/mpeg2 {durationUs=4902190, width=1440, height=1080}
outputFormat={crop-right=1439, color-format=18, slice-height=1080, mime=video/raw, stride=1472, color-standard=1, color-transfer=3, crop-bottom=1079, crop-left=0, width=1440, color-range=2, crop-top=0, height=1080}
decodedFrames=281 elapsedMs=4813 fps=58.38
PASS
```

補足: `MediaCodecInfo.VideoCapabilities.isSizeSupported(1440x1080)`はfalseを返すが、実際のconfigure/start/decodeは成功する。TT01の能力表と実動作が一致しないため、実TSでの検証が必要だった。

### 4.10 合成クリアTSのMPEG-2デコード

FFmpegで生成した1440x1080i MPEG-2 TS:

```text
decodedFrames=1197 elapsedMs=20301 fps=58.96
PASS
```

### 4.11 H.264エンコード

`OMX.hisi.video.encoder.avc`:

```text
colorFormat=2135033992 (COLOR_FormatYUV420Flexible)
frames=90 elapsedMs=1047 fps=85.94
outputBytes=111775
PASS
```

1回目は40.15fps、2回目は85.94fps。どちらも30fpsを超えている。720p30/3Mbpsのリアルタイム変換は可能な見込み。

### 4.12 ストレージ

```text
/data total=11.82GB free=9.0〜9.2GB
ext[0]=/storage/emulated/0/Android/data/com.hakurei.zd1diag/files
writeTest=true
/storage/emulated read=false write=false
/storage/self read=false write=false
```

1時間720p/3Mbpsは約1.35GB。9GBで数本保持可能。TSは保存しない前提。

---

## 5. 主要なハマりどころと対策

### 5.1 TT01のスリープでADBが切れる

- 症状: `adb devices`からTT01が消える。Wi-Fi ADBがオフライン。
- 対策: 開発者向けオプションの「スリープにしない」、HDMI-CEC自動電源OFF無効化、可能なら有線LAN/USB ADB。
- 24時間稼働のGate 0項目。

### 5.2 `coaxd`のTCP bindがPermission denied

- 原因: Androidの`INTERNET`権限がなかった。
- 対策: `AndroidManifest.xml`に`<uses-permission android:name="android.permission.INTERNET" />`を追加。
- localhostでも必要。

### 5.3 `coaxd`の実行

- `nativeLibraryDir/libcoaxd.so`を実行できた。
- 失敗時に`filesDir/coaxd-bin`へコピーして再試行するフォールバックを実装。
- Android 8では`nativeLibraryDir`からの実行が可能。

### 5.4 B25出力が`video/scrambled`のまま

- 原因1: PMTにCA記述子（tag 0x09）が残っている。
- 原因2: 生TSが途中から始まり、先頭にPAT/PMTがない。
- 対策: `TsSanitizer`で先頭PATから開始し、PMTのCA記述子を除去、CRC再計算。
- 特に`program_info_length`の上位4bitは`0xF0`。ここを0にするとPMTが壊れ、MediaExtractorがトラックを認識しない。

### 5.5 `isSizeSupported(1440x1080)=false`でもデコードできる

- TT01のMPEG-2デコーダ能力表は高さ上限1072を返す。
- しかしconfigure/start/実デコードは1440x1080で成功。
- 能力表だけで判断しない。

### 5.6 複数プログラムのTS

- ch21のTSには複数プログラムが含まれる。
- 例: 3088, 3089, 3090（1440x1080 MPEG-2）、3472（320x180 H.264 1seg）。
- 本番では`SERVICE_ID`で主サービスを選ぶか、PMT/PATでフィルタする必要がある。

### 5.7 APK署名の不一致

- 原因: debug keystoreを`build/`内に置いていたため、再ビルドで削除され署名が変わった。
- 対策: `diag-app/keystore/debug.keystore`に固定。
- `INSTALL_FAILED_UPDATE_INCOMPATIBLE`時はTT01だけ`-Uninstall`して再インストール。

### 5.8 Xperiaへの誤インストール防止

- `build.ps1 -Install`は`adb devices -l`から`model:TT01`だけを選ぶ。
- `-Serial`を指定しても、TT01以外なら拒否。
- `install` / `uninstall` / `am start`はすべて`adb -s <TT01>`付き。
- Xperia `CB512CL8KM` / `601SO`には触れていない。

### 5.9 TV画面でログをスクロールできない

- 対策: アクティビティを`android:screenOrientation="landscape"`に固定。
- 診断終了時にレポートを自動保存。
- ADBで取得可能。

---

## 6. ビルド・実行手順

### 6.1 診断APKのビルド

```powershell
cd C:\Users\Hakurei\Documents\ZD1\diag-app
.\build.ps1
```

APK:

```text
C:\Users\Hakurei\Documents\ZD1\diag-app\out\zd1-diag.apk
```

### 6.2 TT01だけにインストール

```powershell
cd C:\Users\Hakurei\Documents\ZD1\diag-app
.\build.ps1 -Install -Serial 192.168.0.250:5555
```

署名不一致時:

```powershell
.\build.ps1 -Install -Uninstall -Serial 192.168.0.250:5555
```

### 6.3 アプリ操作

1. `Request USB permission` → 許可
2. `Start coaxd + pass USB`
3. `B25 decrypt capture`
4. `Decode sample_clear.ts`

### 6.4 レポート取得

```powershell
adb -s 192.168.0.250:5555 pull /sdcard/Android/data/com.hakurei.zd1diag/files/zd1-diag.txt
adb -s 192.168.0.250:5555 pull /sdcard/Android/data/com.hakurei.zd1diag/files/b25-error.log
adb -s 192.168.0.250:5555 pull /sdcard/Android/data/com.hakurei.zd1diag/files/coax-pcsc.log
adb -s 192.168.0.250:5555 logcat -d -s ZD1DIAG > zd1-logcat.txt
```

### 6.5 `coaxd`の再ビルド

```powershell
cd C:\Users\Hakurei\Documents\ZD1
.\tools\build-coaxd.ps1
```

### 6.6 `b25`の再ビルド

```powershell
cd C:\Users\Hakurei\Documents\ZD1
.\native\build-b25.ps1
Copy-Item .\third_party\b25-armv7 .\diag-app\bin\armeabi-v7a\libb25.so -Force
```

---

## 7. 成果物一覧

### 主要ファイル

| パス | 内容 |
|---|---|
| `diag-app/out/zd1-diag.apk` | 診断APK |
| `diag-app/src/com/hakurei/zd1diag/MainActivity.java` | 診断アプリ本体 |
| `diag-app/AndroidManifest.xml` | manifest（INTERNET、landscape、nativeLibs） |
| `diag-app/build.ps1` | APKビルド/インストール（TT01限定） |
| `diag-app/bin/armeabi-v7a/libcoaxd.so` | coaxd |
| `diag-app/bin/armeabi-v7a/libcoax.so` | coax client |
| `diag-app/bin/armeabi-v7a/libb25.so` | b25 |
| `native/winscard_coax.c` | PC/SC shim |
| `native/build-b25.ps1` | b25ビルド |
| `tools/build-coaxd.ps1` | coaxdビルド |
| `docs/CECH-ZD1_TT01_DVR_Design.md` | 設計書 |
| `docs/PROGRESS.md` | 本記録 |

### 検証用ファイル

| パス | 内容 |
|---|---|
| `diag-app/zd1-diag-latest.txt` | 最新レポート |
| `diag-app/zd1-logcat.txt` | logcat |
| `diag-app/sample_capture.ts` | ch21 5秒TS（スクランブル） |
| `diag-app/sample_clear_b25.ts` | B25出力（PMT CAあり） |
| `diag-app/sample_clear.ts` | サニタイズ後クリアTS |
| `diag-app/sample_clear_stripped.ts` | CA除去版 |
| `diag-app/sample_clear_from_pat.ts` | 先頭PAT版 |
| `diag-app/sample_clear_remux.ts` | FFmpeg remux版（検証用） |
| `diag-app/sample_clear_synth.ts` | FFmpeg生成の合成TS |
| `diag-app/b25-error.log` | b25 stderr |
| `diag-app/coax-pcsc.log` | coax pcscログ |

### 参考ソース

- `third_party/coax-main`
- `third_party/libaribb25-master`
- `third_party/PCSC-master`
- `third_party/ffmpeg`
- `third_party/go`
- `third_party/android-ndk-r27d`

---

## 8. 次工程

### 8.1 リアルタイムパイプライン

現在はファイルベース。本番はストリームで繋ぐ。

```text
coaxd /stream (HTTP chunked)
  → b25 (stdin/stdout)
  → TsSanitizer (streaming)
  → MediaExtractor / MediaCodec
  → H.264 720p 3Mbps
  → HLS / MP4
```

必要な作業:

- `coaxd /stream`をInputStreamとして読む。
- `b25`のstdin/stdoutをパイプし、プロセスを常駐させる。
- `TsSanitizer`をストリーム対応にする（TS 188バイト単位、PMTのセクション再組み立て、先頭PAT待ち）。
- MediaExtractorはファイル/`MediaDataSource`前提のため、TSデマルチプレクサを自作するか、パイプ用の一時ファイル/リングバッファを使う。
- 主サービス（例: 3088）を選ぶ。`SERVICE_ID`またはPMT/PIDフィルタ。
- H.264ハードウェアエンコード、HLSセグメント、MP4 remux。

### 8.2 運用・Gate 0残り

- 再起動後のUSB権限復帰。
- 24時間連続稼働、熱throttling、ファン。
- HDMI-CEC/スリープ対策。
- 電源断・アプリ強制終了後の復帰。

### 8.3 プロダクト機能

- EPG（EIT）とチャンネルスキャン。
- 予約、キーワード自動予約、競合、延長追従、再試行。
- HLSライブ/追っかけ。
- MP4ダウンロード、チャプター。
- FirebaseはMVP外（必要なら将来、メタデータの書き込み専用ミラー）。
- PWA（iPhone/Windows）とAndroid TV UI。
- パスワード認証、VPN、メール通知。

### 8.4 未決事項

- チャプターは自動CM検出か手動か。
- ダウンロードはムーブ1回か複数端末か。
- コピー制御をアプリ内でどこまで尊重するか。
- Firebaseを使う場合の予算とegress（MVP外）。
- Androidスマホ用ネイティブアプリの要否。
- 主サービス/チャンネル（ch21/ch22）の確定。

---

## 9. ライセンス・法務・注意

- 本プロジェクトは個人利用・再配布なし・LAN/VPN内を前提とする。
- B-CASカードを認定機器以外で使用することは、B-CAS契約約款に抵触する可能性がある。自己責任で運用する。
- コピー制御（ダビング10等）を回避する実装は行わない。アプリ内で記述子を読み、自主規制として扱う範囲に留める。
- `coax` / `coaxd` はApache-2.0 / GPL-2.0のデュアルライセンス。`coaxd`はGPL-2.0-onlyのファイルを含む。再配布時はソース提供などの条件を確認する。
- `libaribb25`はISCライセンス。
- FFmpegは検証用。再配布する場合はライセンス（LGPL/GPL）に注意する。
- `docs/CECH-ZD1_TT01_DVR_Design.md`に設計上の禁止事項とリスクを記載している。

---

## 10. 付録: 代表ログ

### 10.1 coaxd / カード

```text
coaxd started; usb=/data/user/0/com.hakurei.zd1diag/files/coaxd/usb.sock http=127.0.0.1:40772 alive=true
attach: {"ok":true,"location":"android:054c:04b2"}
card Sony CECH-ZD1 J Smart Card Reader (ID: 6F456DC0541C4EBF): present=true
ATR: 3B F0 12 00 FF 91 81 B1 7C 45 1F 03 99
90 30 00 00 00 → 90 00
```

### 10.2 B25 / サニタイズ / デコード

```text
B25 exit=0
inputBytes=10972996 outputBytes=10972996
processing: finish [13.36 MB/sec]
no EMM receiving request
sanitized: startOffset=13348 patchedPMTs=153 outputBytes=10959648
track[0]=audio/mp4a-latm
track[1]=video/mpeg2 width=1440 height=1080
decodedFrames=281 elapsedMs=4813 fps=58.38
PASS
```

### 10.3 H.264

```text
colorFormat=2135033992
frames=90 elapsedMs=1047 fps=85.94
outputBytes=111775
PASS
```

---

## 11. 最終状態

- Gate 0の主要技術項目（USB、B-CAS、B25、PSIサニタイズ、MPEG-2デコード、H.264エンコード）は完了。
- 24時間連続稼働、再起動後のUSB権限復帰、熱throttlingは未実施。
- TT01ネイティブで、チューナー、B-CAS、B25、PSIサニタイズ、MPEG-2デコード、H.264エンコードまで動作。
- 次の山は「ファイルベースからリアルタイムストリームへの移行」。
- 設計書と本記録を基に、Phase 1（リアルタイム録画パイプライン）へ進める。

---

## 12. 2026-12-13 ベンチ結果（bench-app）

### 12.1 実行環境

- `bench-app/out/zd1-bench.apk` をTT01のみにインストール。
- サンプル: `diag-app/sample_clear_from_pat.ts` を
  `/sdcard/Android/data/com.hakurei.zd1bench/files/sample_clear.ts` に配置。
- 出力: `/sdcard/Android/data/com.hakurei.zd1bench/files/bench-report.txt`。

### 12.2 結果（初回・v1.3時点。最新は§12.5/§12.6）

| テスト | 結果 |
|---|---|
| デコード単体（ヘッドレス、10s） | **2.406x**（572 frames / 9.48s content / 3.94s）。初回1.29xは入力供給の直列化/ドレイン待ち。PASS。 |
| 実時間 720p30（10s） | **0.93x**、出力18.05fps、ドロップ231/572。FAIL。 |
| 実時間 720p15（10s） | 0.93x、出力12.35fps、ドロップ107/572。FAIL。 |
| エンコーダ単体 720p30（5s） | 150供給 → **102エンコード（20.4fps）**、ドロップ48。FAIL。 |
| エンコーダ単体 540p30（5s） | 151供給 → **102エンコード（20.4fps）**、ドロップ49。FAIL。 |
| エンコーダ単体 720p15（5s） | 71供給 → 71エンコード（14.2fps）、ドロップ0。ほぼ15fps。 |
| ByteBuffer 720p30 実時間（10s） | **0.961x**、出力29.00fps（壁）/30.18fps（コンテンツ）、ドロップ0。YUVスケール2.4ms/frame、エンコード0.98ms/frame。FAIL（ペーシング粒度）。 |
| ByteBuffer 720p30 容量（10s） | **1.122x**、出力33.86fps、ドロップ0。YUVスケール1.95ms/frame、エンコード0.70ms/frame。FAIL（1.2x未満）。 |

### 12.3 考察

- デコードは十分。ヘッドレス2.4x。
- Surface入力エンコーダは解像度を下げても20.4fpsで頭打ち。720p30/540p30で同じ。
- ByteBuffer入力エンコーダは診断APKで85.94fps。エンコーダ本体は速い。
- したがって、**Surface入力パスがボトルネック**。次の試作はByteBuffer入力。
  - デコードをByteBuffer出力にし、1440x1080→1280x720のYUVスケールを行う。
  - CPUスケールのコストを測る。30fpsに届かなければmini PC。
- ByteBuffer実測: エンコーダは0.70〜0.98ms/frameで速い。デコーダ出力は1440x1080 NV12（stride=1440, slice=1080）、エンコーダはNV12 1280x720@30。
- 汎用Javaスケーラ25.9ms → 専用8/9・2/3スケーラ12.5ms → **NEON直接スケーラ1.95ms**。
- 容量1.122x、出力33.86fps、ドロップ0。実時間ペーシング0.961xは`Thread.sleep`の粒度起因。
- 新ボトルネックは**デコーダのByteBuffer出力（67.7fps）**。Surfaceデコードは2.4x。
- 次は**Surfaceデコード→GLスケール→readback→ByteBufferエンコード**のハイブリッド、またはデコーダ出力のチューニング（§12.6で実施済み）。
- 温度センサーはTT01で読めず `-1.0C`。熱試験は別途要対応。

### 12.4 次の判断（実施済み）

1. ByteBufferの**ハイブリッド経路**（Surfaceデコード→GLスケール→readback→ByteBufferエンコード）を試作した。
2. ByteBufferデコーダの出力チューニング（入力バッファ数、出力ドレイン、`KEY_OPERATING_RATE`）も試した。
3. 結果は§12.6のとおり。720p30/1.2xには届かず、**TT01単体はNo-Go**。
4. 540pでも1.2xには届かなかった。**バッチ方式（5分TSチャンク、TT01内蔵、1番組60分）を採用**（§13、ADR-016）。

### 12.5 ByteBuffer試作（実測済み）

- `bench-app` に `bb30_rt` / `bb15_rt` / `bb30_540_rt` / `bb30`（容量）を追加。
- 経路: MPEG-2デコード（ByteBuffer）→ CPU YUV420スケール → H.264エンコード（ByteBuffer）。
- 実測（2026-12-13、最新）:
  - 実時間60s **0.969x**、出力 **29.24fps（壁時計）** / 30.18fps（コンテンツ時間軸）、ドロップ0、入力58.48fps。
  - 容量 **1.120x**、出力 **33.82fps**、ドロップ0、入力67.63fps。
  - YUVスケール **1.97ms/frame**（容量）、2.34ms/frame（実時間）、エンコード **0.78〜0.80ms/frame**。
  - デコーダ出力: 1440x1080 NV12、stride=1440、slice=1080。
  - エンコーダ: `OMX.hisi.video.encoder.avc`、NV12 1280x720@30。
- 判定: **FAIL**（実時間1.0x未満、容量1.2x未満）。エンコーダとスケールは速く、デコーダByteBuffer出力がボトルネック。
- 汎用Javaスケーラ25.9ms → 専用8/9・2/3スケーラ12.5ms → **NEON直接スケーラ1.97ms**。
- 次: ハイブリッド/チューニングは§12.6で検証済み。

### 12.6 ハイブリッド / デコーダチューニング追試（実測済み）

#### 12.6.1 デコーダチューニング `bb30_t*`

- `KEY_OPERATING_RATE` 60/120、入力8バッファ、出力dequeue 0usの組み合わせ（`bb30_tall`）。
- 結果: **1.115x、出力33.65fps、入力67.30fps、ドロップ0**。ベースライン1.120x/67.63fpsと有意差なし。
- 判定: **FAIL**。デコーダのByteBuffer出力67.6fpsはチューニングでは動かない。

#### 12.6.2 glReadPixelsハイブリッド `hy30` / `hy30_540`

- 経路: Surfaceデコード → GL 720p/540p → `glReadPixels(RGBA)` → NEON RGBA→NV12 → ByteBufferエンコード。
- 720p30容量: 出力**18.29fps**、73 frames / 9.48s（7.70fps content）、**glReadPixels 28.08ms/frame**、RGBA→NV12 7.66ms、エンコード3.88ms。ドロップ426。
- 540p30容量: 出力**21.44fps**、88 frames（9.29fps content）、glReadPixels **22.47ms/frame**、RGBA→NV12 5.08ms。
- 判定: **FAIL**。`glReadPixels`の同期readbackが支配的で、解像度を下げても1.2xに届かない。
- 参考: `speed`は最初/最後のエンコード時刻から計算されるため、入力ドロップが多い場合は実態を表さない。`output fps (content timeline)`と`encoded`を見る。

#### 12.6.3 ImageReaderハイブリッド `hr30` / `hr30_540`

- 経路: Surfaceデコード → GL 720p/540p → ImageReader(RGBA_8888, 3 buffers) → 別スレッドでNEON RGBA→NV12 → ByteBufferエンコード。
- 720p30容量: 出力**17.53fps**、173 frames（18.26fps content）、image acquire 0.23ms、**RGBA→NV12 10.04ms**、close 0.22ms、eglSwapBuffers 2.66ms、エンコード4.97ms。ドロップ150。
- 540p30容量: 出力**23.70fps**、232 frames（24.48fps content）、RGBA→NV12 5.91ms、エンコード3.60ms。ドロップ89。
- 判定: **FAIL**。非同期readbackで`glReadPixels`は避けられたが、CPU変換とパイプライン待ちで30fpsに届かない。
- 所見: `image acquire`は0.23msと短いが、consumerの実効フレーム時間は約40〜55ms。GPUフェンス待ち、CPU競合、ImageReaderのバッファ循環が残る。RGBA→NV12のNEON変換（`vld4`）も10msと重い。

#### 12.6.4 総合判定

- TT01単体の実時間最良は**ByteBuffer経路の1.12x**（容量33.82fps、実時間0.97x、ドロップ0）。
- 実時間720p30/1.2xは**No-Go**。540pでもReader版23.7fps、glReadPixels版21.4fpsで届かない。
- これを受けて、**バッチ方式（5分TSチャンク、TT01内蔵、1番組60分）を採用**（§13、ADR-016）。
- バッチなら1.12xでよく、夜間/逐次変換で60分番組を90分以内にMP4化する。
- 残余リスク: TSリング2GBの管理、熱80°C停止/70°C再開、60分超の番組はMVP外。


### 12.7 成果物

- `bench-app/out/zd1-bench.apk`
- `bench-app/README.md`
- `bench-app/bench-report-decode10.txt`（2.406x）
- `bench-app/bench-report-enc30-10-early.txt`（初期版。参考）
- `bench-app/bench-report-rt-enc30-10.txt`（実時間720p30。0.93x）
- `bench-app/bench-report-rt-enc15.txt`（実時間720p15）
- `bench-app/bench-report-syn30.txt`（エンコーダ単体720p30。20.4fps）
- `bench-app/bench-report-syn15.txt`（エンコーダ単体720p15。14.2fps）
- `bench-app/bench-report-syn30-540-raw.txt`（エンコーダ単体540p30。20.4fps）
- `bench-app/bench-report-bb30-10.txt`（旧ByteBuffer 720p30 実時間。0.961x）
- `bench-app/bench-report-bb30-capacity.txt`（旧ByteBuffer 720p30 容量。1.122x）
- `bench-app/bench-report-bb30.txt`（最新ByteBuffer 720p30 容量。1.120x、入力67.63fps）
- `bench-app/bench-report-bb30_60.txt`（ByteBuffer 720p30 実時間60s。0.969x、ドロップ0）
- `bench-app/bench-report-bb30_tall.txt`（デコーダチューニング。1.115x、67.30fps）
- `bench-app/bench-report-hy30.txt`（glReadPixelsハイブリッド720p。18.29fps、28.08ms）
- `bench-app/bench-report-hy30_540.txt`（glReadPixelsハイブリッド540p。21.44fps、22.47ms）
- `bench-app/bench-report-hr30.txt`（ImageReaderハイブリッド720p。17.53fps、変換10.04ms）
- `bench-app/bench-report-hr30_540.txt`（ImageReaderハイブリッド540p。23.70fps、変換5.91ms）
- `bench-app/run-test.ps1`（TT01限定のテスト実行/レポート取得）

---

## 13. 2026-12-13 バッチ方式の採用

- 実時間1.2xはNo-Go（§12.6）。ユーザー判断により、**TT01内蔵のみ・1番組60分**でバッチ方式を採用。
- 5分TSチャンクをリング（最大2GB/約20分）に保存し、バッチワーカーが順に変換する。
- 録画中から変換を開始してよい。追いつかなければ夜間にドレインする。
- MP4検証（moov/duration/再生）後にTSチャンクを削除する。失敗時はTSを保持して再試行。
- 1.12x容量でバッチ成立。60分番組を**90分以内**に変換する目標。
- 熱: 80°Cで変換を一時停止、70°Cで再開。録画は継続。
- 60分超の番組は外部ストレージ対応までMVP外。
- 設計v1.5、ADR-016。詳細は `docs/CECH-ZD1_TT01_DVR_Design.md` §4/§6/§14、`docs/RECORDING_PIPELINE.md`。
- 次: チャンク録画、ジョブキュー、変換ワーカー、容量/熱監視を実装し、実チューナーで60分試験を行う。

---

## 14. 2026-12-13 Android側サーバーアプリ `server-app` 実装

設計 v1.5 / ADR-016 のTT01側を、`server-app`（`com.hakurei.zd1dvr`）として実装した。Android Studio/Gradleなしの `aapt` / `javac` / `d8` ビルド。

### 14.1 実装済み

| 領域 | 内容 |
|---|---|
| 常駐 | Foreground Service、`BOOT_COMPLETED`、USB attach/detach、WakeLock/WifiLock |
| チューナー | USB `054c:04b2`、coaxd起動、fd handover、`coax pcsc`、B-CAS probe |
| 録画 | `coaxd /stream` → `b25` → ストリーミング`TsSanitizer` → 5分TSチャンク |
| サニタイズ | PAT 1プログラム化、PMT CA記述子除去、CRC32再計算、PIDフィルタ、スクランブル検査、コピー制御0xC1 |
| 変換 | `MediaExtractor` → MPEG-2 ByteBuffer decode → NEON 1440x1080→1280x720 NV12 → H.264 3Mbps → MediaMuxer MP4。AACパススルー |
| 変換後 | MP4 duration検証、SHA-256、サムネイル、TSチャンク削除、失敗時はTS保持・再試行 |
| キュー | 録画終了後にPENDING→TRANSCODING→完了/失敗。再起動時にPENDING/TRANSCODING/partialを再開 |
| 保持 | 2日 / 4時間 / 6GB、ムーブ猶予24時間、空き容量フロア、録画/変換/ダウンロード中は保護 |
| HTTP | 依存なしJava HTTPサーバー。静的PWA、Range、API、任意HTTPS（PKCS12） |
| 認証 | PBKDF2-HMAC-SHA256 30,000回、16B salt、32B hash、12文字以上、5回/分→5分ロック |
| セッション | HttpOnly/SameSite=Lax Cookie 30日、CSRF、全セッション失効 |
| ムーブ | 32Bチケット、SHA-256保存、6時間、セッション/録画束縛、confirm/cancel、24時間猶予削除 |
| チャプター | 追加/変更/削除、PWAで手動 |
| 管理UI | USB許可、接続確認、パスワード再発行、1/5/10/30/60分録画、停止、変換再試行、スキャン、主サービス選択、予約追加/削除、SMTP、TLS、ログ |
| PWA | ログイン、録画一覧、再生、ダウンロード→保存確認、ムーブ取消、チャプター、状態、予約参照、ログ |
| 通知 | SMTP（STARTTLS/SSL）簡易送信。未設定時はイベント/ログのみ |

### 14.2 割り切り / 未実装

- Ktor/Roomではなく、依存なしJava HTTPサーバーと`SQLiteOpenHelper`。
- Media3 `TsExtractor`ではなく`MediaExtractor`。
- 変換は録画終了後に開始。録画中の並行変換と2GBリングは未実装。60分TS（約5.8GB）+ MP4（約1.25GB）が同時に存在し得る。
- ライブ/HLS/追っかけ、EPG、CM除去、字幕、多重音声、データ放送、60分超は未実装。
- SMTPの自動リトライ、TLS/SMTP秘密のKeystore暗号化は限定的。
- 実チューナーでの1分録画〜変換、60分/熱/再起動のGate 1受入はこれから。

### 14.3 ビルド/APK

```powershell
cd C:\Users\Hakurei\Documents\ZD1
.\server-app\build.ps1
.\server-app\build.ps1 -Install -Serial 192.168.0.250:5555
```

```text
server-app/out/zd1-dvr.apk
```

詳細は `server-app/README.md`。

### 14.4 2026-12-13 実機1分試験

TT01実機で、USB権限→B-CAS→チャンネルスキャン→1分録画→バッチ変換→PWA再生まで確認した。

| 項目 | 結果 |
|---|---|
| チャンネルスキャン | 7ch / 30〜31サービス。主サービス `32705:32705:3080`（NHK総合・名古屋）。UHF 13〜52の40波を約4分で走査 |
| USB / coaxd / pcsc | PASS。`coax pcsc` はUSB attach後に起動するよう修正 |
| B-CAS | `present=true`（`/cards/{id}?probe=1`） |
| 1分録画 | PASS。TSチャンク 97.4MB、status `pending` |
| 録画後処理 | PASS。b25停止→feeder終了→変換開始が即時。`b25Input.close()`で固まる問題を、b25先行終了＋後処理タイムアウトで回避 |
| バッチ変換 | PASS。57.7秒 / 21.8MB / 3.02Mbps / H.264 1280x720 + AAC 48kHz stereo。所要 約72秒 |
| 画質 | 初期実装はクロマプレーンを8/9で壊していた（顔に縦縞）。クロマをUVペア単位で間引くNEON実装に修正し、1080iは1フィールド選択でデインターレース |
| MP4検証 | ffprobeでduration/size/bitrate/streamsを確認。PWAの`<video>`で再生 |
| Range | `206` / `Content-Range: bytes 0-99/...` |
| ダウンロードチケット | 32B乱数（43文字base64url）、6時間、`206`、`X-Recording-SHA256` |
| ムーブ | confirm後 `403`、cancel後 `available` に復帰 |
| チャプター | 追加/一覧/削除 PASS |
| PWA | ログイン、録画一覧、再生、サムネイル、状態、ログ、チャプター PASS |
| 再起動復旧 | 変換前に再インストールしても、`pending`のTSチャンクから変換を再開 PASS |

未実施: 60分録画+90分以内変換、24時間稼働、熱throttling、再起動後のUSB権限自動復帰、TLS/CA、SMTP実送信、iPhone実機。

### 14.5 外部アクセス（既定: Tailscale VPN）

- Firebase HostingはTT01のLAN内サーバーへ逆プロキシできないため、Firebase案は不採用。
- **既定はTailscale VPN + TT01のローカルCA HTTPS**。利用者1人・iPhone/Windows・録画MP4閲覧では、追加アカウント/ドメイン/ヘルパーが不要で最も無難。
- TT01のアプリ内蔵HTTPサーバーは`0.0.0.0:8080`（HTTP）または`0.0.0.0:9443`（PKCS12 TLS）。SANは`node.tailcbb149.ts.net`、`100.118.165.22`、`192.168.0.250`。**8443はChromecast（Widevine）が使用中**のため9443を採用。
- Tailscale Androidアプリは`tailscale serve`/`tailscale cert`を提供しないため、公開信頼TLSが必要な場合のみヘルパーのTailscale Serve/Caddyを使う。
- Cloudflare Tunnel + Accessは「VPNアプリなしの公開URL」が必要な場合の代替として残す。常時稼働ヘルパーで`cloudflared`を動かし、TT01はLAN内HTTPのまま。
- TT01上でも `cloudflared-linux-armhf` は起動したが、Androidに `/etc/resolv.conf` がなくDNS解決できず、Cloudflareを使う場合もヘルパー方式。
- ローカルCA/サーバー証明書の生成と配布を`tools/make-zd1-cert.ps1` / `tools/enable-zd1-https.ps1`に実装。サーバー証明書はiOSの825日制限を避けて365日。CAは `https://node.tailcbb149.ts.net:9443/zd1-ca.cer` でも配布。
- ポート指定なしURLは、WindowsヘルパーのTailscale Serve + ローカル`zd1-proxy.exe`で実現。プロキシは`-ca`でTT01のローカルCAを信頼し、`https://s9408602.tailcbb149.ts.net/`（tailnet限定・443・有効なTailscale証明書）から`/healthz`、ログイン、CA配布を確認。
- 実測: `https://node.tailcbb149.ts.net:9443/` と `https://s9408602.tailcbb149.ts.net/` の両方で `/healthz` 200、ログイン成功、`/zd1-ca.cer` 200（`application/x-x509-ca-cert`）。CAに対する証明書チェーン検証OK、SAN一致、有効期限365日。PWAはSecure Context、Service Worker登録、`serverUrl=https://node.tailcbb149.ts.net:9443`。
- Goプロキシのkeep-alive由来の投機的TLS接続で`Handshake failed`ログが頻発したため、`DisableKeepAlives: true`に変更（TT01は`Connection: close`）。ハンドシェイク中断はINFO扱いに下げた。
- TT01管理UIに`パスワードを設定`を追加。ユーザーが12文字以上を自分で決められる。設定後は全セッション失効。ログイン後は30日Cookieで維持。
- PBKDF2 210,000回はTT01でログイン約10.2秒（Serve経由約13秒）だったため、30,000回へ変更。実測は直接約1.6秒、Serve経由約2.3秒。旧ハッシュはログイン成功時に自動再ハッシュ。ログイン後のstatus/録画一覧は30〜40ms（Serve経由status約200ms）。
- CloudflareのQuick Tunnelで `/healthz` とPWAログインを確認済み（テスト後停止）。名前付きTunnel + AccessはCloudflareアカウント/ルートドメインのログインが必要。
- 詳細: `docs/EXTERNAL_ACCESS.md`、`server-app/README.md` §5.5。

### 14.6 実測メモ

- 1分TS: 97〜98MB（約13Mbps）。60分で約5.8GB。MP4は約1.25GB/時（3Mbps）。
- 変換速度: 57.7秒のMP4を約72秒で生成（約0.8x）。設計の1.12xより遅いが、60分番組でも90分以内に収まる見込み。
- TSチャンクは変換成功後に削除。失敗時は保持して再試行。
- 映像は1フィールド選択のため、動きの多い場面では垂直解像感がやや落ちる。必要ならGLボブ/ブレンドへ置換。

---

## 15. 2026-12-13 EPG（番組表）とWebUI予約

### 15.1 実装

- `EitParser`（PID 0x12のセクション組立、CRC32検証、present/following + schedule）と `AribText`（ARIB STD-B24 8bit文字デコード、EUC-JP経由）を追加。
- EITはクリア送出のため、B-CASカードもb25も使わない。`coaxd /stream` をチャンネルごとに約25秒受信する。
- `EpgCollector` が `programs` テーブルへ保存。DBはv1→v2へ移行（`PRIMARY KEY (service_id,event_id,start_at)`）。
- 録画中は取得を中断し、録画開始時は取得中のスキャンを止める。自動取得はアイドル時1時間間隔、失敗時10分後に再試行。
- API: `GET /api/v1/epg`、`GET /api/v1/epg/status`、`POST /api/v1/epg/refresh`、`POST/DELETE /api/v1/reservations`。
- PWA: 日付・サービス切替付きの番組表、番組詳細、予約/取消。予約済みの番組は色を変える。
- 設計A6をv1.6で改訂（予約はPWA可、録画開始/停止とスキャンはTT01本体）。

### 15.2 実測（2026-12-13）

- 5秒の `sample_clear_b25.ts` からEIT 98セクション、255イベント（重複除去後92番組、2026-12-12〜12-19）。
- スクランブル済みの `sample_capture.ts` でもEITは同一に取れることを確認（EITはクリア）。
- TT01実機: CH13 176件 / CH18 68件 / CH19 73件を各25秒で取得。DBの `programs` は318行。
- 予約の作成〜自動録画開始は未検証（次の確認項目）。

### 15.3 未実装

- 番組延長の追従、キーワード自動予約、AI推薦。
- 予約の編集（時刻・長さ）。取消して作り直す。
- EPGの差分マージ最適化（現在は毎回REPLACE）。

### 15.4 PWA表示改善（2026-12-13）

- 番組表は「現在-2時間」より前を非表示にし、初期スクロールを現在-2hに合わせた。現在放送中の長い番組は開始位置を現在-2hでクリップして表示する。
- チャンネルは物理チャンネル（CH13/CH18/CH19/CH21/CH22/CH29/CH30）でグループ化。既定は折りたたみで、`▸/▾`で個別展開、`全展開/全折りたたみ`で一括切替。展開状態は`localStorage`に保存。
- サービス選択をグループ単位（CHxx）に変更。ワンセグ/データ放送（`partial=true` または `type=192`）は表示対象外。
- Service Workerのキャッシュを`zd1-shell-v4`へ更新。

### 15.5 連続番組の予約競合を修正（2026-12-13）

- 予約の競合判定が前後30秒マージン込みだったため、Aの終了＝Bの開始の連続番組が409で拒否されていた。
- 競合判定を実際の番組時間（`startAt`〜`startAt+durationSec`）に変更。境界が接するだけなら競合しない。
- 録画は前30秒から開始できるが、**必ず番組終了時刻で停止**する（`marginAfter=0`、残り時間を計算）。録画中に次の予約を追加してもオーバーランしない。
- 実機APIで検証: 10:00-10:30と10:30-11:00の予約が両方作成でき、10:15開始の重複予約は409。テスト予約は削除済み。

### 15.7 PWA/EPG表示改善（2026-12-13）

- EPGタイトル末尾の「毖橳」等の文字化けを修正。ARIBの追加記号/JIS X 0213をEUC-JPで誤変換していたため、JIS X 0208以外の2バイト集合は破棄する。再取得後の20:00番組タイトルが正常なことを確認。
- 番組表は「現在-2時間」より前へ戻れないようにした。日付入力を今日以降に制限し、今日の横スクロールを現在-2hでクランプ。
- iPhone/iPadのみ、チャンネル列をリモコンキーID（東海=1、Eテレ=2、NHK総合=3、中京=4、CBC=5、メ～=6、ぎふ=8）＋各社バッジの68px表示に変更。Windows/Androidは従来の名前表示。`?compact=1`でPCからも確認可能。
- 録画中一覧は番組開始時刻・実経過時間・実サイズ・サービス名を表示するようにした（5秒ごとに更新）。
- 5分チャンク（約500MB）がTT01のMediaExtractorで開けないため、1分チャンクに変更。PAT/PMTのprogram_numberをサービスIDではなく1へ正規化（39936等の高ID対策）。既存の19:00録画は`tools/tsfix`（ARMバイナリ）でPAT/PMTを書き換え、1分ピースに分割して再変換。USB権限を再許可後に変換が開始し、`20261213_185930_39936_mBHi.mp4.tmp`が成長することを確認（20:34時点で42MB）。

### 15.10 PC変換と長尺録画（2026-12-13）

- Windowsヘルパーでの変換を追加。`tools/zd1-pc-transcode.ps1` がadbでTSを取得し、ffmpegで720p H.264/AACに変換、TT01へ戻して `POST /api/v1/recordings/<id>/finalize` で完了処理（サムネイル/SHA-256/メタデータ/TS削除）。
- 本体だけでも完了可能。`POST /api/v1/recordings/<id>/retry` とPWAの「変換を再試行」で、従来の`TranscodeWorker`（1分チャンク→連続TS）を再実行する。
- 60分超の予約は**15分パートに自動分割**（最大180分）。例: 60分→4パート。各パートは約2GBのTS / 約330MBのMP4で、MediaMuxerの約650MB停止を避け、パートごとに変換・TS削除できる。
- 実機API検証: 60分予約が10:00/10:15/10:30/10:45の4パートになり、削除も確認。失敗録画は`canRetry=true`。
- `finalize`/`retry` は認証+CSRF必須。

### 15.8 連続TS変換（2026-12-13）

- 1分ピースを個別に変換すると、MPEG-2デコーダがPES/GOP境界で停止した（19:00録画は42MBで約80分停止）。
- 変換前に全チャンクを`chunk_00000_merged.ts`へ結合し、連続TSとして変換するよう`TranscodeWorker`を修正。各オリジナルは結合後に削除して容量を一定に保つ。
- 結合後は約1.0xで進行（21:58:55開始、27秒でMP4.tmp 10.5MB）。30分番組の変換は約30分。
- 1分チャンクは録画の耐久性のため維持し、変換時だけ結合する。

### 15.6 EPGクエリ修正（2026-12-13）

- EPGは保存される（`/api/v1/epg/status` の `programs` が1613）のに、`/api/v1/epg?from=...&to=...` が常に0件を返し、PWAが「この日の番組表はありません」になる不具合を修正。
- 原因: `DvrDatabase.listPrograms` の `(start_at + duration_sec * 1000) > ?` は、SQLiteでは式に型親和性がなく、TEXTでバインドされた引数との比較が型順序（数値 < テキスト）で常にfalseになっていた。
- 修正: `CAST(? AS INTEGER)` で数値比較に変更。TT01実機で2026-12-13の137件が返り、PWAに137ブロック表示されることを確認。

### 15.11 容量表示・PC変換表示・録画境界（2026-12-14）

- 容量内訳を`mp4Bytes`（録画MP4）と`tsBytes`（`files/staging`のTSキャッシュ）に分離。`otherBytes`は使用量からMP4・TS・サムネイルを引いた残り（DB/ログ/APK等）。PWAは「MP4 / TS / その他」を表示する。実機で`mp4=119,598,995`、`ts=3,059,849,648`、`other=3,227,530,941`、合計が`total-free`と一致することを確認。
- Windows PC変換の状態をAPI/PWAへ追加。`POST /api/v1/recordings/<id>/external` に`{action:start|progress|stop, phase, progress, message}`を送ると、`/api/v1/status`の`externalTranscode`とPWAの「PC変換中」チップ・進捗バー・録画一覧バッジに反映される。10分間更新がなければ`stale=true`。
- PC変換開始時はTT01側の変換キューから同じ録画を外す（`TranscodeWorker.cancelQueued`）。TT01側で変換中の録画は競合を避けるため開始を拒否する。
- `tools/zd1-pc-transcode.ps1`を改善。`-Id`省略時は変換候補を一覧から選択、TSを16MBブロックの`dd skip/count`で取得して進捗表示、60秒応答なしで最大3回再試行、ffmpegの`-progress`からエンコード％を送信、失敗時は状態を解除してTSを保持。`-Encoder auto`はQSV→libx264フォールバック。
- 録画末尾に5秒の余白を追加（`RecordingTask`の`tailMs`）。15分パート分割では最終パートだけ+5秒とし、途中パートの開始遅れを防ぐ。予約の`marginAfterSec=5`でAPIから確認（115分=8パート、margins=`0,0,0,0,0,0,0,5`）。
- 開始時刻が過去の番組は「現在から番組終了まで」に切り詰めて予約可能にした。終了済みは拒否。実機APIで5分前に開始した10分番組が`start=now+2s / dur=298s / marginAfter=5`で作成できることを確認。
- EPGの横スクロールが端に達したときにページ全体が動かないよう、`overscroll-behavior-x: contain`とタッチ境界ガードを追加。PWAのService Workerを`zd1-shell-v10`へ更新。

将来: OpenAI互換APIで数日分の番組タイトルを取得し、キーワード検索から予約まで行うAI予約を検討（未実装）。

### 15.12 プレイヤー全画面とWindows GPU変換（2026-12-14）

- 再生領域を動画のアスペクト比に合わせ、`max-width`/`max-height`の両方で縮小するよう変更。16:9の動画を16:9でない箱に`width:100%`で入れて黒帯が出る問題を解消。
- プレイヤーに「全画面」ボタンを追加。`position:fixed`のシアターモードで画面全体を使い、章一覧は隠す。横向きでは`object-fit:cover`で画面を埋め、縦向きでは動画全体を表示する。
- Windows変換のGPU使用を確認。`ffmpeg -loglevel verbose`で`Initialized an internal MFX session using hardware accelerated implementation`、`h264_qsv`のハードウェアセッションを確認。
- QSVを「MPEG-2デコード（mpeg2_qsv）→ VPPデインターレース/720pスケール（vpp_qsv）→ H.264エンコード（h264_qsv）」のフルGPU経路に変更。失敗時はソフトウェアデコード+QSV、さらにlibx264へフォールバック。
- PWAのPC変換表示に`encoder`を追加し、「Intel QSV (GPU)」「libx264 (CPU)」を表示。
- Androidのtoybox `dd`は2GiBを超える`skip`ができない（`skip=2048`で0バイト）。0〜2047MiBは16MBブロック、残りは`skip=2047`から連続`dd`で読む方式に変更。
- TS取得が途中で失敗しても部分TSを保持し、同じコマンドで続きから再開するようにした。60秒停止時は最大3回再試行。取得ブロックは`-BlockMiB`（8〜64、既定32）で変更可能。
- 実TS 15秒でのエンコード実測: フルQSV 3.83秒（3.9x）、QSVデインターレースoff 3.55秒（4.2x）、ソフトウェアデコード+QSV 9.66秒（1.55x）、libx264 15.58秒（0.96x）。品質を優先してdeinterlace=2を既定にする。
- PCがスリープするとffmpegのspeedが0.01xまで落ちるため、`SetThreadExecutionState`で変換中のスリープを防止するようにした。
- 別ネットワーク実測: TailscaleはDERP(tok)経由でdirect未確立。HTTP Range 0.45MB/s、adb 0.6〜0.8MB/s。3GBの取得は約1.2時間かかるため、そのネットワークでは変換を中断し、部分TSを保持した。

### 15.13 PC変換TUI・起動ランチャー・終端破損対策（2026-12-14）

- `tools/zd1-pc-transcode.cmd` を追加。ダブルクリックで `powershell -ExecutionPolicy Bypass` を呼ぶため、既定のExecutionPolicyでも実行できる。引数なしで起動したときだけ終了時にpauseする。
- PowerShell側をTUI化。`↑↓`で録画を選択し、Enterで開始。上部に **全体プログレスバー** と **TS取得／エンコード／アップロード／完了処理の4本のフェーズバー** を常時表示する。色は完了=緑、実行中=黄、再試行=橙、エラー=赤。
- TUIが使えない環境（リダイレクト、`-NoTui`）では5秒間隔のプレーン表示にフォールバックする。
- 取得・変換・アップロード・`/finalize`・TS削除までを1回の実行で完結。`-ListOnly`で変換候補だけ確認できる。
- 取得は部分TSから再開。既に検証済みMP4があれば取得・エンコードを省略してアップロードから再開する。アップロードは`adb push`のリモートサイズを1秒ごとに確認して進捗表示する。
- Android toybox `dd`の2GiBシーク制限に対応（2047MiBまでブロック取得、残りは`skip=2047`から連続取得）。
- QSVフルGPUの終端失敗対策:
  - `-err_detect ignore_err -fflags +discardcorrupt` を追加
  - `-map 0:v:0 -map 0:a:0?` で不要ストリームを除外
  - `-max_muxing_queue_size 4096`
  - エンコード時は`+faststart`を付けず、成功後に`-c copy -movflags +faststart`で7秒程度のremux
  - ffmpegが非0終了でもffprobeで「映像あり・期待時間の90%以上」なら有効なMP4として採用
- 実測: 19:00「NHKニュース7」3.06GB TSを、エラー耐性付きフルQSVで **30:26.79 / 703,472,195B / 1280x720 / H.264+AAC** に変換。ffmpegは`exit=0`、speed 8.89x。faststart remux後、TT01へpush（3.1MB/s）して`/finalize`、`completed`、TS削除まで確認。
- 19:45の失敗パート（12:04 / 1.18GB）を新スクリプトで検証。`Intel QSV フルGPU`で8.63x、262.7MB / 12:02に変換し、faststart remuxまで成功。`adb push`は275,472,224Bを2.2MB/sで転送できたが、Windows PowerShell 5.1で`Start-Process.ExitCode`がnullになり「転送失敗」と誤判定した。リモートサイズ一致を成功条件に変更し、同録画は手動finalizeで`completed`を確認。
- 15:26パート（1.49GB）の再取得中にadbが一時`device offline`になり、3回再試行がすべて即失敗。`adb disconnect/connect`を再試行前に実行するよう追加。部分TS（44MB）から再開し、**Intel QSV フルGPU 7.88x / 337.6MB / 15:24** に変換、アップロード、`/finalize`完了。
- 192933の実行では、`adb push`中に1秒ごとにリモートサイズを取得してアップロード進捗を表示できた。`Start-Process.ExitCode`がnullでもリモートサイズ一致で成功扱いにする修正が有効だった。
- `tools\zd1-pc-transcode.cmd` を `cmd /c ... -ListOnly` で起動し、ExecutionPolicy Bypassと日本語表示を確認。TUIは既定、`-NoTui`はプレーン表示。
- 2つの15分パート（194500 / 192933）と19:00の30分番組が`completed`になり、staging TSは削除済み。MP4はそれぞれ275,472,224B / 354,028,590B / 703,472,195B。
- TUIの実関数を使った表示テストで、ヘッダー、TS取得/エンコード/アップロード/完了処理の4本のフェーズバー、全体バー、メッセージ行を確認。日本語のEast Asian Widthを考慮して`Fit-Text`を表示幅ベースに修正し、枠の折り返しを解消。
- 変換候補から`sizeBytes=0`（TSなし）を除外。API呼び出しは30秒、`adb push`は120秒進捗なしで中断するタイムアウトを追加。
- 候補は`-ListOnly`で確認可能。実行例: `tools\zd1-pc-transcode.cmd -Password <pw> -ListOnly -NoTui`。

### 15.14 予約削除・録画中サムネイル・EPGロゴ・TT01変換失敗（2026-12-14）

- 録画を削除したとき、その`reservationId`の予約もDBから削除するよう`StorageManager`を変更。PWAも削除後に予約一覧とEPGの予約色を即時更新する。
- 起動時に「録画が存在しないcompleted/failed予約」を削除する`cleanupOrphanReservations()`を追加。23:00の起動ログでNews Watch 9の2/4〜4/4など、録画のない予約が削除された。
- 録画中・変換待ちのサムネイルを専用SVG（`recording.svg` / `converting.svg`）に変更。録画中は赤いREC、変換中は青いスピナーを表示し、画像取得失敗時も同じプレースホルダへフォールバックする。Service Worker v19。
- EPGロゴの原因を特定。CDTのロゴPNGは**パレットを持たない8bitインデックスPNG**で、ブラウザがデコードできず黒画像/非表示になっていた。ARIB STD-B24の既定CLUT（PLTE 256色 + tRNS）を付加する`LogoStore.withPalette()`を追加し、既存ロゴも起動時に修復するようにした。
- 既存のNHKロゴ2件を修復し、PWAのEPGで`naturalWidth=64 / naturalHeight=36`で表示されることを確認。`logoUrl`に`?v=<mtime>`を付け、ブラウザの1時間キャッシュを更新する。
- 民放各局のロゴは、現時点のSDT/CDTからlogo transmission descriptor/PNGが取得できておらず、NHKのみ表示可能。EPG取得のたびに`LogoStore`へ供給されるため、放送されれば追加される。
- TT01側の変換失敗は、`20261214_220007`〜`224504`の4パートすべてが`Failed to instantiate extractor.`で即失敗。アプリ再起動・再インストールでは解消せず、`media.extractor`はシェル権限で再起動できない。TSは保持されておりPC変換は可能。TT01再起動でメディアサービスを初期化する必要がある。
- 変換失敗時のユーザー向けメッセージを追加: 「TT01のメディアサービスが停止しています。TT01を再起動してください（TSは保持されています）」。
- 23:30に予約があるため、再起動は予約後またはTVでUSB再許可できるタイミングで行う。
- 23:30の10分予約も同じ`Failed to instantiate extractor.`で失敗したため、予約終了後にTT01を再起動。再起動後、失敗パート`20261214_220007_39984_04G0`を`/retry`したところ、8秒で35フレーム・377KBの出力が始まり、変換が進行。メディアサービスが原因だったことを確認。USB権限は再起動で外れたため、チューナー利用にはTV側で再許可が必要。

### 15.15 iPhoneダウンロードとChrome iOS（2026-12-14）

- iOS PWAのダウンロードは、`download-ticket`を`await`した後に`a.click()`するとユーザージェスチャが失われ、ダウンロードが始まらない。iPhoneでは録画一覧の「ダウンロード」を**直接GETリンク**（`target=_blank`、Content-Disposition: attachment）に変更した。
- `GET /api/v1/recordings/<id>/download` は、既存のチケット方式に加えて**認証済みセッションのみ**でも許可する。チケットなしでも`206 / Content-Disposition / Content-Range`を返すことをcurlで確認。
- iPhoneで直接ダウンロードした場合、`moveState=downloading`になり、戻った後に「保存を確認」でムーブ確定する。デスクトップは従来のチケット方式を維持。
- iPhone Chromeの`Load failed`は、Chrome iOSがユーザーインストールしたローカルCAを無視する/独自DNSを使う場合があるため。`node.tailcbb149.ts.net:9443`はSafari/PWA、Chromeは公開証明書の`https://s9408602.tailcbb149.ts.net/`を使う。どちらもだめならChrome iOSではローカルCA運用が不可能なためSafariを使う。
- ログイン画面にChrome iOS向けの注意書きを追加。PWA v20。

### 15.16 変換前サムネイルとWindows連続処理（2026-12-15）

- 変換前・失敗・partialの録画が`icon.svg`（ZD1アプリのロゴ）になっていたため、専用の`unconverted.svg`（変換前 / Recorded TS）を追加。録画中=`recording.svg`、変換中=`converting.svg`、変換前/失敗=`unconverted.svg`に整理。Service Worker v21。
- Windows連続処理用に`tools/zd1-pc-batch.ps1`を追加。変換候補を順番に子プロセスで処理し、`-Watch`で新規候補も監視する。`-Max`で件数制限。
- 表示: `対象 X件 / 完了 Y件 / 失敗 Z件 / 残り N件`、`TT01録画中: R件`、全体バー、現在の録画、子プロセスのフェーズ進捗。
- `tools\zd1-pc-transcode.cmd`の引数なし起動にメニューを追加:
  - `1` 1件だけ
  - `2` 連続処理（新規も監視）
  - `-Continuous`を直接指定してもよい。
- PC処理優先ゲートを追加。`POST /api/v1/pc-mode {active:true}`で`TranscodeWorker`をpausedにし、実行中の装置側変換は`cancelled`にする。PCスクリプトは30秒ごとにハートビート、終了時に`active:false`。3分ハートビートが無い場合は自動再開。
- これによりWindows連続処理中は、新しい録画が終わってもTT01側で変換を開始しない。キューは保持され、PC終了後に未処理分だけ装置側が再開する（PC変換済みはcompletedでskip）。
- 実測: 再起動後の装置側変換は1/4で889秒/328MBまで進んだ後MediaMuxerで停止。PCモード導入後、`zd1-pc-batch.ps1 -Max 1`で連続処理の1件目を検証中。

### 15.17 iPhone共有保存の自動ムーブ確定（2026-12-15）

- iPhone PWAの共有シート方式で、共有完了後もサーバー側が`moveState=downloading`（保存確認待ち）のまま残り、再読み込みのたびに「保存を確認」と確認ダイアログが必要だった。共有シートが正常に閉じたら`POST .../move/confirm`を自動送信し、行を「ムーブ済み」にするよう変更。
- 保存確認待ちの行に「保存確認待ち」バッジと「ダウンロード取消」ボタンを追加。`move/cancel`は`ticket_issued`/`downloading`の保留状態も取り消せるようにし、録画を削除せず再ダウンロード可能に戻す。
- ダウンロードダイアログの説明文を「読み込む」→「共有して保存」→共有シートで「ファイルに保存」→自動で保存確認、に更新。Service Worker v24。
- 検証: `zd1-shell-v24`配信、`保存確認待ち`表示・取消ボタン・自動確認コードをブラウザで確認。23:30の録画はムーブ済み、192933/194500は保存確認待ち（取消可能）。

### 15.18 iPhone PWAの旧UI残留対策とダウンロード確認モーダル廃止（2026-12-15）

- iPhone PWAで「ダウンロードを押しても保存されず『保存の確認』画面が出る」「挙動が変わらない」報告への対策。旧`app.js`がホーム画面PWAのサスペンド状態や旧Service Workerに残っている場合、サーバー更新後も古いdesktop経路（チケット発行→`a.click()`→確認モーダル）が動き続ける。
- Service Worker v25: 旧キャッシュを削除して新SWが有効化されたとき、開いている全クライアントを`client.navigate()`で再読み込みさせ、旧app.jsのまま残留しないようにした。シェル取得も`cache: 'no-store'`。
- PWA v25: ヘッダーとアカウント欄にバージョン表示を追加。ダウンロードダイアログにも`v25 / iOS: はい|いいえ`を表示し、端末判定と反映バージョンを確認できるようにした。
- アカウント欄に「最新版に更新」ボタンを追加（Service Worker登録解除・Cache Storage削除・クエリ付き再読込）。PWA復帰時と5分ごとに`registration.update()`を実行。
- iOS判定を強化（`navigator.standalone`、MacIntel+touch、Macintosh UA+touch）。EPGの`IS_IOS`も同じ判定に統一。
- ダウンロード後の「保存の確認」確認モーダルを完全に廃止。iOSの共有完了時は従来どおり自動で`move/confirm`、desktopの通常ダウンロードも1.2秒後に自動で`move/confirm`（モーダルなし）。保存待ちの行は「保存待ち」バッジ、「保存済みにする」ボタン（1タップで確定、確認ダイアログなし）、「ダウンロード取消」ボタンに整理。
- 検証: APK再ビルド・インストール後、`https://node.tailcbb149.ts.net:9443/`で`zd1-shell-v25`、ヘッダー`v25`、ダイアログの`v25 / iOS: いいえ`（PC）、`保存の確認`文言と確認モーダル呼び出しが消えていることを確認。

### 15.19 Safari通常タブを優先（2026-12-15）

- iPhoneではPWA（ホーム画面のstandalone）より**Safariの通常タブ**の方が安定し、ダウンロードも標準のダウンロードマネージャで保存できるため、Safari通常タブを優先する方針にした。
- `isIOSStandalone()`を追加（`navigator.standalone`または`display-mode: standalone`）。共有シート方式のダイアログは**インストール済みPWAだけ**に限定。
- iOSのSafari/Chrome通常タブでは、`/api/v1/recordings/<id>/download`への通常リンクをクリックして**標準ダウンロード**を開始する。5秒後に自動で`move/confirm`し、保存できなかった場合は各行の「ムーブ取消」で24時間以内に戻せる。
- ヘッダー/アカウント/Service Workerをv26へ更新。PWAは表示・再生用、iPhoneのダウンロードはSafari通常タブ推奨とする。

### 15.20 TSのみ録画の保存・外部再生とエンコード負荷の整理（2026-12-15）

- 変換失敗・変換待ちでMP4がなくTSチャンクだけ残っている録画を外部プレーヤーで再生できるよう、`GET /api/v1/recordings/<id>/ts`を追加。`files/staging/<id>/chunk_*.ts`を仮想連結して1本のMPEG-TSとして配信する（`Content-Type: video/mp2t`、`Content-Disposition: attachment`、Range/HEAD対応）。
- `HttpServer.Response`に複数ファイル連結配信（`files()`）を追加。2チャンク（1000B+500B）のテスト録画で、全件取得1500Bと`Range: bytes=995-1004`→`206 AAAAABBBBB`、Content-Dispositionの日本語ファイル名を確認。テスト録画は削除APIで片付け済み。
- 録画JSONに`tsAvailable` / `tsBytes` / `tsOnly`を追加。PWA v27ではTSのみの録画に「TSあり」バッジと「TSを保存」ボタンを表示し、保存後にVLC等の外部プレーヤーで再生する案内を出す（ブラウザの`<video>`はMPEG-2 TSを直接デコードできないため）。
- 録画中・変換中のTSは保存不可（409）。ムーブ済み・削除済みは403。
- エンコード負荷の実測根拠: TT01単体は720p30/3Mbpsで容量1.12x・実時間0.97x（ByteBuffer経路、デコーダ出力が約30fpsでボトルネック）と重く、MediaMuxerが出力約328MBで停止する。Windows QSVフルGPUは実測6.6〜8.9xで軽い。サイズ削減は別処理ではなく、同じエンコード時のビットレート/解像度でほぼ決まり、追加負荷は小さい。既存MP4の再エンコードは別途フルエンコードになり非効率。

### 15.21 録画中のPAT/PMT誤停止を修正（2026-12-15）

- 12:00の「ニュース」（`20261215_115930_39936_fkxg`）が6分30秒・588MBで`PAT/PMTを取得できませんでした（サービスID 39936）`によりpartial停止した。ログでは録画開始1秒後に`PMT更新: service=39936 PCR=511 ES=2`が出ており、実際にPAT/PMTは取得できていた。
- 原因: `TsSanitizer.isReady()`が`patEmitted && pmtEmitted && !esPids.isEmpty()`を毎回ライブ参照していたため、watchdogスレッドがPMT更新直後などに一時的に未readyと判定すると、録画開始20秒以降ならいつでも録画を打ち切っていた。保存済みTSの末尾3MBを確認してもPAT(PID 0)・PMT(PID 496)・映像/音声ESが揃っており、TS自体は正常。
- `TsSanitizer`に`readyOnce`（volatile）を追加し、一度でもPAT/PMTとES PIDが揃ったら以後はwatchdogのPSIタイムアウトで録画を止めないようにした。取得時に`PAT/PMT取得: service=... ES=...`をログ出力。
- 既存の588MB TSはv27の「TSを保存」からVLC等で再生可能。MP4化はWindows PC変換を使う（TT01のバッチ変換は588MB結合TSで`Failed to instantiate extractor`となり失敗するため）。
- APK再ビルド・Tailscale ADB経由でインストール済み。チューナー/USB/B-CAS正常。

### 15.22 Windows変換のパスワード保存とADB自動選択（2026-12-15）

- `tools\zd1-pc-transcode.cmd`からの実行でパスワード入力を毎回求めないよう、`tools\zd1-pc-common.ps1`を追加。初回にログイン成功したパスワードをWindows DPAPI（`ConvertFrom-SecureString`、現在のWindowsユーザー紐付け）で`%APPDATA%\ZD1\pc-password.dat`に保存し、次回から`Resolve-Zd1Password`で自動使用する。パスワード未保存時のみ初回入力を求める。
- PCのネットワーク変更で`192.168.0.250:5555`が見つからなくなったため、ADBシリアルを自動選択する`Resolve-Zd1AdbSerial`を追加。既定を`-Serial auto`に変更し、接続済みの`adb devices`からTT01（`ro.product.model=TT01`）を優先、次に`100.118.165.22:5555`、`node.tailcbb149.ts.net:5555`、`192.168.0.250:5555`を順に試す。`-Serial`を旧LANアドレスで明示した場合も失敗時に自動フォールバックする。
- `zd1-pc-batch.ps1`はログイン後にADBを解決して子プロセスへ渡す。単発の`zd1-pc-transcode.ps1`も同じ共通処理を使用。
- テスト: 3スクリプトのPowerShell構文解析エラー0、DPAPI保存パスワードの読出し成功、`zd1-pc-transcode.ps1 -ListOnly -NoTui`が**パスワード入力なし**で`ADB: 100.118.165.22:5555`を自動選択し、`20261215_115930_39936_fkxg`（ニュース 6:30 / 561.5MB）を候補表示。旧LANシリアル明示でもTailscale IPへフォールバックすることを確認。

### 15.23 出力を1280x720 / 2Mbps / 30fpsへ変更（2026-12-15）

- Windows PC変換のffmpeg設定を変更。全エンコーダ（QSV/NVENC/AMF/libx264）で`-b:v 2M -maxrate 2M -bufsize 4M`、ソフトウェア経路は`yadif=0:-1:0,scale=1280:720,fps=30,setsar=1,format=nv12`、QSVフルGPU経路は`vpp_qsv=w=1280:h=720:deinterlace=2:framerate=30,setsar=1`。音声はAAC **64k**（`-c:a aac -b:a 64k`）へ変更。TT01内蔵Transcoderの音声はAACパススルーのため変更なし。
- TT01内蔵Transcoderも`OUT_BITRATE=2000000`、Result既定`bitrate=2000000`（1280x720 / 30fpsは従来どおり）へ変更し、APK再ビルド・インストール済み。
- 6秒サンプルでQSVフルGPU/ソフトウェアQSVとも出力`1280x720 / r_frame_rate=30/1 / avg_frame_rate=30/1`を確認（サンプルは静止画中心のため実測平均0.9〜1.0Mbps、上限2Mbps）。
- 既存の完了済みMP4は3Mbps時代のまま。今後の変換（中断中のニュースTS取得は61MBから再開可能）から2Mbpsになる。

### 15.24 予約一覧の分割まとめ表示と録画詳細（2026-12-15）

- 予約APIの`reservationJson`に、その予約IDに紐づく録画情報（`recordingId` / `recordingStatus` / `recordingError` / `recordingSizeBytes` / `recordingDurationMs` / `recordingTranscodeProgress` / `recordingCompletedAt` / `recordingMoveState`）を追加。`DvrDatabase.findRecordingByReservation()`で取得。
- PWA v28の予約一覧で、タイトル末尾の`(1/4)`等を解析して同一`serviceId`・ベースタイトル・`createdAt`・分割数の予約を1行にまとめるようにした。
  - 例: `ワールドビジネスサテライト ／ 予約済み（4/4） ／ 58分 ／ 4パート ／ 取消（4）`
  - グループ取消は未完了パートをまとめて取消。
- 予約ステータスを録画結果込みで詳細表示:
  - `予約済み`、`録画中`、`録画失敗`、`未実行`、`取消済み`
  - `録画完了・変換待ち`、`録画完了・変換中 n%`、`録画完了・変換完了`、`録画完了・変換失敗`、`録画完了（一部）`
  - TSが残っている失敗は`録画失敗（TSあり）`とし、サイズとエラー理由を表示
  - 変換完了時は`MP4 xxx MB`、ムーブ済み/保存待ちも表示
- 検証: APIで`reservationStatus`と録画情報の紐付けを確認。ブラウザで12:00ニュース=`録画失敗（TSあり） 561.5MB`、13:00ニュース=`録画完了・変換失敗`、分割予約が1行（4パート/取消4）で表示されることを確認。APK再ビルド・インストール済み。

### 15.25 PC保存のみ（アップロードなし）オプション（2026-12-15）

- `zd1-pc-batch.ps1`と`zd1-pc-transcode.ps1`に`-NoUpload`、`-OutputDir`を追加。`-NoUpload`ではTS取得・H.264エンコード後、adb pushと`/finalize`を行わず、検証済みMP4をPCに保持する。
- `-OutputDir`未指定時の保存先は`マイ ビデオ\ZD1`（取得できない場合は`%USERPROFILE%\Videos\ZD1`）。MP4はそのまま残し、作業用TSは既定で削除（`-KeepTemp`で保持可）。再実行時は同じMP4があれば取得・エンコードを省略。
- TUIのフェーズ表示を`アップロードなし` / `PC保存`に変更し、完了時に保存先パスを表示。`Set-External`は`stop / done / PCに保存しました（アップロードなし）`で解除。
- バッチのヘッダーに`保存先: PCのみ（アップロードなし） / <path>`を表示し、結果を`PCに保存`と表示。`-Continuous`にも`NoUpload`/`OutputDir`を引き継ぐ。
- `zd1-pc-transcode.cmd`のメニューに`3) 連続処理してMP4をPCに保存（アップロードしない）`を追加。単発は`-NoUpload`指定でも利用可能。
- 構文解析・`-ListOnly -NoUpload`の起動・保存先決定を確認。実変換テストは別のPC変換が実行中だったため外部変換競合(409)で実施できず。テスト用録画・MP4は削除済み。
