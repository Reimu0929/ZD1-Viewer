# ZD1 Bench

CECH-ZD1J / DOCOMO TT01 の Gate 1 性能を測る、ファイルベースのベンチマークAPKです。

- パッケージ: `com.hakurei.zd1bench`
- 出力: `bench-app/out/zd1-bench.apk`
- 対象: TT01 のみ（`model:TT01` 以外にはインストールしない）
- 入力: `sample_clear.ts`（サニタイズ済みTS）
- 出力: `bench-report.txt`（APKの外部ファイル領域）

## ビルド / インストール

```powershell
cd C:\Users\Hakurei\Documents\ZD1\bench-app
.\build.ps1 -Install -Serial 192.168.0.250:5555
```

TT01 の `model` が `TT01` でない場合、`build.ps1 -Install` は拒否します。Xperia にはインストールしません。

## サンプルTSの配置

```powershell
adb -s 192.168.0.250:5555 shell mkdir -p /sdcard/Android/data/com.hakurei.zd1bench/files
adb -s 192.168.0.250:5555 push .\sample_clear_from_pat.ts `
  /sdcard/Android/data/com.hakurei.zd1bench/files/sample_clear.ts
```

`sample_clear.ts` は、PMTのCA記述子が除去され、先頭PATから始まるクリアTSを使ってください。  
`sample_clear_patched.ts` はMediaExtractorが映像トラックを認識しませんでした。

## 実行

UIのボタン、またはADBのIntentで実行します。

```powershell
# 10秒の実時間デコード
adb -s 192.168.0.250:5555 shell am start -n com.hakurei.zd1bench/.MainActivity `
  --es test rt_decode --ei runs 2 --ez autoFinish true

# 10秒の実時間 720p30 エンコード
adb -s 192.168.0.250:5555 shell am start -n com.hakurei.zd1bench/.MainActivity `
  --es test rt_enc30_10 --ez autoFinish true

# エンコーダ単体 720p30
adb -s 192.168.0.250:5555 shell am start -n com.hakurei.zd1bench/.MainActivity `
  --es test syn30 --ez autoFinish true
```

レポート取得:

```powershell
adb -s 192.168.0.250:5555 pull `
  /sdcard/Android/data/com.hakurei.zd1bench/files/bench-report.txt
```

> ADBで連続実行する場合は、各テストの前に
> `adb -s 192.168.0.250:5555 shell am force-stop com.hakurei.zd1bench`
> を実行し、5秒待ってから開始してください。前のテストが動いていると、
> 新しいIntentが無視されることがあります。レポートの`date`と`mode`も確認してください。

## モード

| mode | 内容 |
|---|---|
| `decode` | デコード単体。SurfaceTexture＋pbuffer。表示vsyncなし。 |
| `enc30` | デコード → GL 720p → H.264 3Mbps、30fps。 |
| `enc60` | 同、60fps。 |
| `mp430` | 同、30fps＋MP4 mux（映像のみ）。 |
| `decode_rt` | デコード単体をPTSで実時間ペーシング。 |
| `enc30_rt` | 720p30をPTSで実時間ペーシング。 |
| `enc15_rt` | 720p15を実時間ペーシング。 |
| `enc30_540_rt` | 540p30を実時間ペーシング。 |
| `syn30` | デコーダなし。GLから30fpsをエンコーダへ供給。 |
| `syn15` | 同、15fps。 |
| `syn30_540` | 同、540p30。 |
| `bb30` / `bb30_rt` | デコードByteBuffer → CPU YUVスケール → エンコーダByteBuffer。720p30。 |
| `bb15_rt` | 同、720p15。 |
| `bb30_540_rt` | 同、540p30。 |
| `bb30_t60` / `bb30_t120` | ByteBuffer経路でデコーダに `KEY_OPERATING_RATE` を指定。 |
| `bb30_t8` | ByteBuffer経路で入力バッファを8個先行供給。 |
| `bb30_t0` | ByteBuffer経路で出力dequeueのタイムアウトを0usに。 |
| `bb30_tall` | 上記チューニングの組み合わせ。 |
| `hy30` / `hy30_rt` | Surfaceデコード → GL 720p → `glReadPixels` → NEON RGBA→NV12 → エンコーダByteBuffer。720p30。 |
| `hr30` / `hr30_rt` | Surfaceデコード → GL 720p → ImageReader → 別スレッドでNEON RGBA→NV12 → エンコーダByteBuffer。720p30。 |

- `_rt` は「実時間ペーシング」。入力TSをPTSに合わせて流すため、ドロップ0が合格条件。
- `_rt` なしは「容量測定」。入力を最速で流すため、入力側のドロップは想定内。容量が1.2x以上あるかを見る。
- `syn` はエンコーダ単体。デコーダ/GL入力の影響を切り分ける。

**解像度**: デコードは入力TSのフル解像度（1440x1080）。エンコードは **1280x720（720p）**、`540`モードだけ **960x540**。フルサイズ（1440x1080）でのエンコードはしていません。設計ターゲットが720p/3Mbpsなので、ベンチもターゲットサイズで測っています。

## ByteBuffer試作

Surface入力エンコーダの20fps上限を避けるため、**デコードByteBuffer → CPU YUVスケール → エンコーダByteBuffer**のモードを実装しました。

```powershell
adb -s 192.168.0.250:5555 shell am force-stop com.hakurei.zd1bench
Start-Sleep -Seconds 5
adb -s 192.168.0.250:5555 shell am start -n com.hakurei.zd1bench/.MainActivity `
  --es test bb30_10 --ez autoFinish true
```

レポートで見る値:

- `bb decoder output: ... color=... stride=... slice=...`
- `bb encoder color=... semi=...`
- `yuv scale avg: ... ms/frame`
- `output fps (content)` / `dropped`
- `result`

2026-12-13の実測（最新）:

| 項目 | 実時間ペーシング（60s） | 容量（ペーシングなし） |
|---|---|---|
| 速度 | **0.969x** | **1.120x** |
| 出力（壁時計） | **29.24fps** | **33.82fps** |
| 出力（コンテンツ時間軸） | 30.18fps | 30.18fps |
| 入力 | 58.48fps | **67.63fps** |
| ドロップ | 0 | 0 |
| YUVスケール | 2.34ms/frame | **1.97ms/frame** |
| エンコード | 0.80ms/frame | 0.78ms/frame |
| デコーダ出力 | 1440x1080 NV12、stride=1440、slice=1080 | 同左 |
| エンコーダ | `OMX.hisi.video.encoder.avc`、NV12 1280x720@30 | 同左 |

**結論**:

- **NEONスケーラ（8/9パターンを16バイト単位で処理）で1.97ms/frame**。汎用25.9msから大幅短縮。
- ByteBufferエンコーダも0.78〜0.80ms/frameで速い。
- **容量1.120x、出力33.82fps、ドロップ0**。目標1.2xまで約7%。
- 実時間60sは**0.969x**。起動遅延とペーシングの影響で1.0x未満だが、ドロップ0、入力58.48fps。容量の余裕は約12%。
- ボトルネックは**デコーダのByteBuffer出力（67.6fps）**。Surfaceデコードは2.4xだが、ByteBuffer出力はコピーで約1.12x。
- デコーダチューニング（`KEY_OPERATING_RATE`等）は67.30fpsで改善なし。
- `glReadPixels`/ImageReaderハイブリッドも1.2x未達。**TT01単体720p30/1.2xはNo-Go**。次はmini PC（N100/QSV）または1.12x受容。
- 配列JNI版（14.2ms）は無効化。DirectByteBuffer+NEON版を採用。

## ハイブリッド経路 / デコーダチューニング（試作）

ByteBufferデコーダの出力が67.6fpsで頭打ちになったため、3つの追実験を同じAPKに入れました。

### 1. glReadPixelsハイブリッド `hy30`

```
Surfaceデコード（2.4x） → GLで1440x1080→1280x720 → glReadPixels(RGBA)
  → NEONでRGBA→NV12（BT.709 limited） → エンコーダByteBuffer
```

- Surface入力エンコーダの20fps上限を避けつつ、デコーダのByteBuffer出力コピーも避ける。
- `glReadPixels` はボトムアップなので、NEON変換時に上下反転する。
- 出力色はBT.709 limited-range。SD/BT.601は未対応（必要なら検出して切り替える）。
- レポートの `glReadPixels avg` と `rgba->nv12 avg` が新しいコスト。

### 2. Readerハイブリッド `hr30`

```
Surfaceデコード → GLで720p → ImageReader(RGBA_8888, 3 buffers)
  → 別スレッドでNEON RGBA→NV12 → エンコーダByteBuffer
```

- `glReadPixels`の同期readbackを避け、GPUレンダリングとCPU変換をパイプライン化する。
- `eglSwapBuffers` でImageReaderへqueueし、consumerスレッドが `acquireNextImage()` で取り出す。
- レポートの `image acquire` / `eglSwapBuffers` / `image close` で待ち時間を切り分ける。
- `hr30_540` で540pも測れる。

### 3. デコーダチューニング `bb30_t*`

- `bb30_t60` / `bb30_t120`: `KEY_OPERATING_RATE` = 60/120。
- `bb30_t8`: 入力バッファを8個先行供給。
- `bb30_t0`: 出力dequeueのタイムアウトを0us。
- `bb30_tall`: 120 + 8 + 0us。

比較は以下で実行します。

```powershell
.\run-test.ps1 -Test hy30 -Runs 2
.\run-test.ps1 -Test hr30 -Runs 2
.\run-test.ps1 -Test hy30_540 -Runs 2
.\run-test.ps1 -Test hr30_540 -Runs 2
.\run-test.ps1 -Test bb30 -Runs 2
.\run-test.ps1 -Test bb30_tall -Runs 2
```

`run-test.ps1` はTT01（`model:TT01`）だけを対象にし、レポートを `bench-report-<test>.txt` に保存します。



## 2026-12-13 の実測結果（TT01）

| テスト | 結果 | 判定 |
|---|---|---|
| デコード単体（ヘッドレス） | **2.406x**（572 frames / 9.48s content / 3.94s） | PASS（1.2x以上） |
| 実時間 720p30 | **0.93x**、出力 **18.05fps**、ドロップ **231** / 572 | **FAIL** |
| 実時間 720p15 | 0.93x、出力 12.35fps、ドロップ 107 / 572 | FAIL |
| エンコーダ単体 720p30 | 150フレーム供給 → **102エンコード（20.4fps）**、ドロップ48 | **FAIL** |
| エンコーダ単体 540p30 | 151フレーム供給 → **102エンコード（20.4fps）**、ドロップ49 | **FAIL** |
| エンコーダ単体 720p15 | 71フレーム供給 → **71エンコード（14.2fps）**、ドロップ0 | ほぼ15fps |
| ByteBuffer 720p30（実時間10s） | **0.979x**、出力29.55fps（壁）/30.18fps（コンテンツ）、ドロップ0、YUVスケール2.34ms/frame、エンコード0.80ms/frame | **FAIL**（ペーシング/起動遅延） |
| ByteBuffer 720p30（実時間60s） | **0.969x**、出力29.24fps（壁）/30.18fps（コンテンツ）、ドロップ0、入力58.48fps | **FAIL**（1.0x未満） |
| ByteBuffer 720p30（容量） | **1.120x**、出力33.82fps、ドロップ0、YUVスケール1.97ms/frame、エンコード0.78ms/frame、入力67.63fps | **FAIL**（1.2x未満） |
| ByteBuffer 720p30 チューニング `tall` | **1.115x**、出力33.65fps、入力67.30fps、ドロップ0 | **FAIL**（改善なし） |
| ハイブリッド `hy30`（720p30容量） | 出力**18.29fps**、73 frames / 9.48s（7.70fps content）、glReadPixels **28.08ms**、RGBA→NV12 7.66ms、エンコード3.88ms | **FAIL** |
| ハイブリッド `hy30_540`（540p30容量） | 出力**21.44fps**、88 frames（9.29fps content）、glReadPixels **22.47ms**、RGBA→NV12 5.08ms | **FAIL** |
| Readerハイブリッド `hr30`（720p30容量） | 出力**17.53fps**、173 frames（18.26fps content）、acquire 0.23ms、RGBA→NV12 **10.04ms**、close 0.22ms、swap 2.66ms、エンコード4.97ms | **FAIL** |
| Readerハイブリッド `hr30_540`（540p30容量） | 出力**23.70fps**、232 frames（24.48fps content）、RGBA→NV12 5.91ms、エンコード3.60ms | **FAIL** |


### 解釈

- **デコードは十分**。ヘッドレスで2.4xあり、SurfaceViewの0.97xは表示vsyncの影響だった。初回の1.29xは入力供給の直列化/ドレイン待ちの影響で、4バッファ先行供給にしたら2.4xになった。
- **Surface入力のH.264エンコーダが約20fpsで頭打ち**。720p30でも540p30でも同じ102フレーム/5秒なので、解像度ではなくSurface入力パスの制限。
- 診断APKの**ByteBuffer入力エンコーダは85.94fps**（合成YUV、720p30）。エンコーダ本体には余裕がある。
- したがって、TT01で720p30を成立させるには、**Surface入力ではなくByteBuffer入力**のパイプライン（デコード→YUVスケール→エンコーダ）を試す価値がある。
- ByteBufferの実測では、**エンコーダ0.78〜0.80ms/frame**、**NEONスケーラ1.97ms/frame**。入力は**67.6fps**で頭打ち。
- 容量**1.120x**、出力33.82fps、ドロップ0。実時間60sは**0.969x**、ドロップ0。実時間の不足は主に起動遅延とペーシングで、容量自体は1.12x。
- デコーダチューニング（`KEY_OPERATING_RATE`、入力8、出力待ち0us）は**67.3fps**で改善なし。ボトルネックはデコーダのByteBuffer出力コピー。
- `glReadPixels`ハイブリッドは**28.08ms/frame**（720p）、22.47ms（540p）で、同期readbackが支配的。FAIL。
- ImageReaderで非同期化しても、720pは**17.5fps**、540pは**23.7fps**。RGBA→NV12が10.0ms/5.9msで、CPU変換とパイプライン待ちが残る。FAIL。
- したがって、**TT01単体の実時間720p30/1.2xはNo-Go**。最良はByteBuffer経路の**1.12x**（実時間0.97x、ドロップ0）。
- これを受けて、**バッチ方式（5分TSチャンク、TT01内蔵、1番組60分）を採用**（設計v1.5、ADR-016）。1.12x容量で夜間/逐次変換する。
- 60分超の番組は外部ストレージ対応までMVP外。

### 制限

- 映像のみ。音声AACパススルーは未測定。
- 合成モードは固定色フレーム。実映像の圧縮負荷は別。
- 温度センサーはTT01で読めず `-1.0C`。
- 実時間モードのPTSはサンプルTSのPTS。A/V同期の正式評価は音声込みで別途必要。
- `sample_clear_from_pat.ts` を `sample_clear.ts` として使用。
- `bench-report-*.txt` は生ログです。ADBで連続実行した場合、取得順のずれでファイル名と`mode`が一致しないことがあります。判定は上の実測結果表を使ってください。

## ファイル

| パス | 内容 |
|---|---|
| `src/com/hakurei/zd1bench/MainActivity.java` | UI、Intent、レポート表示 |
| `src/com/hakurei/zd1bench/BenchRunner.java` | デコード/GL/エンコード/mux/合成/ByteBuffer/ハイブリッド |
| `jni/bench_scaler.c` | NEON NV12スケーラ、RGBA→NV12変換 |
| `run-test.ps1` | TT01限定のテスト実行/レポート取得 |
| `build.ps1` | ビルド、TT01限定インストール |
| `out/zd1-bench.apk` | ビルド済みAPK |
| `bench-report-*.txt` | 実測レポート |
