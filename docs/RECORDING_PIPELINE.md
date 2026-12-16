# 録画パイプライン詳細設計

- 対象: CECH-ZD1J × DOCOMO TT01 自宅DVR
- 版: 1.1（2026-12-13）
- 前提: 設計書 v1.5、`docs/PROGRESS.md` のGate 1実測
- 目的: `coaxd /stream` のTSを**5分チャンク**として一時保存し、**バッチで** H.264/AAC のMP4へ変換してTT01に保存する。TSはMP4検証後に削除する。リアルタイム出力は要求しない。

---

## 1. スコープ

- 1チューナー、1サービス、1録画。
- 入力: ISDB-TのTS（MPEG-2 Video + AAC）。
- 出力: MP4（H.264 720p / 3Mbps + AACパススルー）。
- **バッチ**: 録画はTSチャンクを書き続け、変換ワーカーが順次MP4化する。1.0xを下回ってもリング（最大2GB）で吸収し、夜間にドレインしてよい。
- **1番組60分まで**。60分超は外部ストレージ対応までMVP外。
- 非スコープ: ライブ視聴、HLS、字幕、多重音声、データ放送、CM除去、複数同時録画。

---

## 2. プロセス構成

```text
┌─────────────────────────────────────────────────────────────┐
│ TT01 Android App (Kotlin)                                    │
│                                                              │
│  Scheduler ──► RecordingController                           │
│                   │                                          │
│                   ├─ HTTP reader ──► coaxd /stream           │
│                   ├─ b25 process  ◄── coax pcsc ◄── coaxd    │
│                   ├─ TsSanitizer                             │
│                   ├─ TS chunk writer (5 min, ring 2GB)       │
│                   └─ BatchWorker (recording中/夜間)          │
│                        ├─ Media3 TsExtractor                 │
│                        ├─ MediaCodec MPEG-2 decode → Surface │
│                        ├─ GL deinterlace/scale → encoder     │
│                        ├─ MediaCodec H.264 encode            │
│                        ├─ MediaMuxer MP4                     │
│                        └─ validate → delete chunks           │
│                                                              │
│  Room / files / notifications                                │
└─────────────────────────────────────────────────────────────┘
        │ USB 054c:04b2                    │ HTTP 127.0.0.1:40772
        ▼                                  ▼
   CECH-ZD1J                           coaxd (Go)
                                           │
                                           ├─ /stream
                                           ├─ /tuners
                                           └─ /cards
```

### 2.1 プロセス一覧

| プロセス | 役割 | 起動 | 終了 |
|---|---|---|---|
| `coaxd` | USBチューナー制御、`/stream`、`/cards` | アプリ起動時/USB接続時 | アプリ終了時（監督） |
| `coax pcsc` | B-CASカードをPC/SCソケットとして公開 | coaxd起動後 | アプリ終了時 |
| `b25` | stdinのTSをスクランブル解除してstdoutへ | 録画開始時 | 録画終了時 |
| Androidアプリ | パイプライン、mux、API、UI | 常駐 | — |

- `coaxd` はUSBのfdを`LocalSocket`のSCM_RIGHTSで受け取る。USB権限がないと起動できない。
- `b25` は `ENABLE_ARIB_STREAM_TEST` ビルド。`td.c` で `sfd=0`（stdin）、`dfd=1`（stdout）に固定されている。
- `b25` は `PCSCLITE_CSOCK_NAME` 環境変数で `coax pcsc` のUnixソケットを指す。
- `b25` の引数は `-m 1 -s 1 -v 0` を基本とする。
  - `-m 1`: EMMをカードへ送る（カード運用に必要）。
  - `-s 1`: nullパケットを除去。
  - `-v 0`: stderrの進捗出力を止める（ログ汚染防止）。
- `b25` の異常終了は録画失敗として扱う。勝手に再起動して同じMP4へ継続しない（PTS/PSIの連続性が壊れるため）。

---

## 3. データフロー

```text
[1] GET /stream
     │  chunked TS (188-byte packets)
     ▼
[2] b25 (stdin/stdout)
     │  clear TS
     ▼
[3] TsSanitizer
     │  PAT/PMT rewrite + PID filter
     ▼
[4] TS chunk writer
     │  staging/<id>/chunk_00001.ts (5 min)
     │  ring max 2GB / about 20 min
     ▼
[5] BatchWorker (recording中 or 夜間)
     │
     ├─ Media3 TsExtractor
     │    │ video samples, audio samples, formats, PTS
     │    ├──────────────► [6] Video decode (MediaCodec MPEG-2)
     │    │                     │ Surface
     │    │                     ▼
     │    │                [7] GL deinterlace/scale 720p
     │    │                     │ encoder input Surface
     │    │                     ▼
     │    │                [8] H.264 encode 3Mbps
     │    │
     │    └──────────────► [9] Audio passthrough (AAC)
     │
     ▼
[10] MediaMuxer MP4 (one file per recording)
     │
     ▼
[11] validate (moov/duration/play) → delete chunks → DB
```

### 3.1 チャンク・バッチの状態

```text
RECORDING
  → PENDING (録画終了、変換待ち)
  → TRANSCODING
  → DONE (MP4検証済み、TS削除)
  / FAILED (TS保持、再試行可)
```

- 録画中もBatchWorkerを起動してよい。変換が追いつけばリングは小さいまま。
- BatchWorkerは`ChunkDataSource`で`chunk_00001.ts`...を連結し、Media3には連続TSとして見せる。次のチャンクが未完成ならブロックして待つ。
- 変換が遅い/熱で停止した場合はリングに溜め、録画終了後にドレインする。
- リングが2GB（約20分）に達したら録画をpartial停止する。TSは捨てない。
- MP4は`<id>.mp4.tmp`に書き、finalize/検証後にrenameする。
- 失敗時は`.tmp`を削除し、TSチャンクを保持して再試行する。成功後にTSを削除する。
```

---

## 4. 各段の設計

### 4.1 [1] coaxd /stream

**リクエスト**

```http
GET /stream?system=ISDBT&freq=521142857&lock_timeout=10s&sync=on HTTP/1.1
Host: 127.0.0.1:40772
X-Coax-Priority: 100
```

- `system=ISDBT` は固定。
- `freq` はサービスが属する物理チャンネルの周波数（Hz）。ch21=521,142,857、ch22=527,142,857。
- `sync=on` で先頭のTS同期を確認。ノイズを録画しない。
- `lock_timeout=10s`。失敗時はHTTPエラー（409/502）が返る。
- `X-Coax-Priority: 100` で録画を優先。スキャンは負の値。
- `bytes` / `for` はテスト用。本番では指定しない。
- **接続がリース**。切断するとチューナーが解放される。録画停止はHTTP接続を閉じる。

**HTTPクライアント**

- OkHttpまたはKtor Client。chunkedレスポンスを`InputStream`で読む。
- 読み取りタイムアウトは10秒。ただし、ストリームが一時的に止まる場合があるので、`readTimeout`は30秒程度。
- 受信バイト数をメトリクスに記録。
- HTTPステータスが200以外なら、本文のJSONエラーを読んで録画失敗にする。

**注意**

- coaxdの`copyStream`は、クライアントが読まないとバックエンドでドロップする。録画パイプラインが遅いまま読み続けないこと。遅延が閾値を超えたら録画を停止する（§7）。
- USB切断時はHTTP接続が切れる。`EOFException`/`IOException`を検知してpartial終了。

---

### 4.2 [2] b25

**起動**

```text
nativeLibraryDir/libb25.so -m 1 -s 1 -v 0
  stdin  ← HTTP stream
  stdout → TsSanitizer
  stderr → ring buffer (last 64KB)
  env: PCSCLITE_CSOCK_NAME=<app files>/coaxd/pcscd.comm
```

**前提**

- `coax pcsc` が起動し、ソケットが存在すること。
- B-CASカードが挿入されていること（`/cards` で `present=true`）。
- `b25` は起動時にカードを初期化する。初期化に失敗したら録画を開始しない。

**入出力**

- 入力: 64KB単位のTS。`b25` は `read()` ごとに `put()`/`get()` し、`_write()` で即時出力する。
- 出力: クリアTS。PMTにはCA記述子が残るため、[3]で除去する。
- `-s 1` でnullパケットを除去。PCR/PSI/PESは残る。

**監督**

- `ProcessSupervisor` が `isAlive` を1秒ごとに確認。
- 異常終了時:
  - 録画中なら、受信済みのMP4をfinalizeし、状態を`partial`にする。
  - 再試行は録画全体を最初からやり直す（同一ファイルへ追記しない）。
  - メール/ローカル通知。
- 録画停止時:
  - HTTPストリームを閉じる。
  - `b25` のstdinをclose。
  - 最大5秒待つ。終了しなければ `destroy()`。
  - stdoutの残りをdrainしてからfinalize。

**B-CAS**

- `-m 1` でEMMを処理。カードの有効期限更新に必要。
- カード抜去/差し替えを検知したら、録画をpartialで終了。
- APDU/鍵はログに出さない。`b25` のstderrはエラー行のみ保存し、カード情報はマスクする。

---

### 4.3 [3] TsSanitizer（ストリーミング）

**目的**

1. 選択したサービスだけを残す（PIDフィルタ）。
2. PATを1プログラムに書き換える。
3. PMTからCA記述子（tag 0x09）を除去する。
4. CRC32を再計算する。
5. Media3 TsExtractorがクリアなTSとして解釈できるようにする。

**入力**

- 188バイト固定のTSパケット。`0x47` で始まる。
- `b25 -s 1` によりnullパケットは少ないが、存在してもよい。

**出力**

- PAT（PID 0）: 選択サービスのみ。
- PMT（選択サービスのPMT PID）: CA記述子除去済み。
- 映像PID、音声PID、PCR PID。
- 必要ならSDT（PID 0x11）を除去（Media3は不要）。PIDフィルタで落とす。

**サービス選択**

- `service_id` はISDB-TではPMTの`program_number`と一致する。
- PATを解析し、`program_number == service_id` のPMT PIDを得る。
- PATに該当がなければ、PMTが来るまで待つ（最大10秒）。
- PMTの`PCR_PID`、各ESの`elementary_PID`と`stream_type`を取得。
  - `stream_type=0x02`: MPEG-2 Video
  - `stream_type=0x0F`: AAC ADTS
  - `stream_type=0x11`: AAC LATM（今回は対象外。検出したら警告）
- 映像/音声PIDをPIDフィルタに登録。

**PAT書き換え**

- `section_length`、`transport_stream_id`、`version_number`、`current_next_indicator`、`section_number`、`last_section_number`を維持。
- プログラムループを1件だけにする。
- CRC32を再計算。
- 元のPATが複数セクションに分かれる場合は、選択プログラムを含むセクションだけを出す。ISDB-Tでは通常1セクション。

**PMT書き換え**

- `program_info_length`のCA記述子（tag 0x09）を除去。
- 各ESの`ES_info_length`のCA記述子を除去。
- `CA_identifier_descriptor`（tag 0x89?）は残してもよいが、Media3に影響しない。必要なら除去。
- `section_length`を再計算。
- CRC32を再計算。
- `version_number`が変わったら、PIDフィルタを更新し、新しいPMTをそのまま出す。

**セクション組み立て**

- PIDごとにセクションバッファを持つ。
- `payload_unit_start_indicator=1` のとき、`pointer_field`を読み、その位置からセクション開始。
- セクションが188バイトを跨ぐ場合は、次パケットのpayloadを連結。
- `section_length`に達したら完成。
- 1パケットに複数セクションがある場合は、順に処理。
- `continuity_counter`の不連続を検知したら、組み立て中のセクションを破棄。
- `discontinuity_indicator=1` でも破棄。
- `transport_error_indicator=1` のパケットは捨てる（映像/音声の破損を防ぐ）。

**CRC32**

- MPEG-2のCRC-32:
  - 多項式: `0x04C11DB7`
  - 初期値: `0xFFFFFFFF`
  - 出力反転なし、最終XORなし
- テーブルを事前計算。
- `section_length`を含むセクション全体（CRCフィールドを除く）を計算し、CRCフィールドに書き込む。

**PIDフィルタ**

- 通すPID:
  - 0x0000（PAT）
  - 選択サービスのPMT PID
  - 映像PID
  - 音声PID
  - PCR PID（映像PIDと同一ことが多い）
- 落とすPID:
  - 他プログラムのPAT/PMT/PES
  - SDT/EIT（MVPでは不要）
  - ECM/EMM（B25後は不要）
  - null（0x1FFF）
- PCRが別PIDの場合は通す。
- PMT更新でPIDが変わったら、フィルタを差し替える。

**スクランブル検査**

- `transport_scrambling_control != 0` のパケットを数える。
- B25後にこれが残る場合、復号失敗。10パケット以上で録画失敗にする。
- ログにサービスIDとカウントを出す（鍵は出さない）。

**コピー制御**

- PMTの`digital_copy_control_descriptor`（tag 0xDE）を解析し、`copy_control_type`と`encryption_mode`を記録。
- ポリシー:
  - `copy_never`（1）: ストリーミングのみ、ダウンロード不可。
  - `copy_once`（2）: ムーブ1回。
  - `copy_no_more`（3）: ムーブ1回。
  - `copy_free`（4）: 制限なし。
  - 不明/記述子なし: `copy_once`として扱う（保守的）。
- これはアプリ内の自主規制であり、DRMではない。設計書§19の方針に従う。

**パフォーマンス**

- 入力は1サービスで約8〜12Mbps（約1〜1.5MB/s）。Kotlinで十分。
- アロケーションを避け、`ByteArray`を再利用。
- PSIは約100msごとに来る。CRC計算はセクション数KBのみ。

**単体テスト**

- `sample_clear.ts` を使い、以下を検証:
  - PATが1プログラムになる。
  - PMTからCA記述子が消える。
  - CRC32が正しい（再計算値と一致）。
  - 映像/音声PIDだけが残る。
  - PMT version変更でフィルタが更新される。
  - 分割セクション/pointer_fieldが正しく組み立てられる。

---

### 4.4 [4] Media3 TsExtractor

**なぜMedia3か**

- `TsExtractor` はTSのPAT/PMT/PESを解析し、映像/音声サンプルとPTS/DTSを出す。ExoPlayerのライブTSで使われている実績がある。
- `MediaExtractor` はパイプや追記ファイルに弱い。`TsExtractor` は `ExtractorInput` を実装すれば、ブロッキングするストリームから直接読める。
- 自作PAT/PMT/PESパーサより、実装量とバグリスクが小さい。

**構成**

```kotlin
val extractor = TsExtractor()
val input = DefaultExtractorInput(dataReader, 0, C.LENGTH_UNSET)
val output = object : ExtractorOutput {
    override fun track(id: Int, type: Int): TrackOutput = ...
    override fun endTracks() { ... }
    override fun seekMap(seekMap: SeekMap) { ... }
}
extractor.init(output)
while (running) {
    val result = extractor.read(input, positionHolder)
    // RESULT_CONTINUE / RESULT_END_OF_INPUT / RESULT_SEEK
}
```

- `DataReader` はリングバッファからブロッキングで読む。`open`/`close`/`getLength`/`getPosition`/`read` を実装。
- `SeekMap` は `SeekMap.Unseekable(C.TIME_UNSET)` を返す。
- `TrackOutput` は `SampleQueue`（Media3の公開クラス）または独自キューでサンプルを蓄積。
- `format(MediaFormat)` でデコーダを構成。
- `sampleData`/`sampleMetadata` でサンプルをキューへ。
- `endTracks()` で全トラックの準備完了。映像/音声のトラックを特定。

**トラック選択**

- 映像: `mime=video/mpeg2` の最初のトラック。
- 音声: `mime=audio/mp4a-latm` の最初のトラック。
- それ以外（字幕/データ）は無視。
- 音声がない場合は映像のみで続行。

**PTS/DTS**

- `sampleMetadata(timeUs, flags, size, offset, cryptoData)` の `timeUs` を使う。
- 映像のPTSをデコーダへ、音声のPTSをmuxerへ。
- PTSの不連続（PCRジャンプ）を検知したら、`TimestampAdjuster` で補正するか、録画をpartialで終了する。MVPは後者（安全側）。

**注意**

- `TsExtractor` はPMTのCA記述子を見るとスクランブル扱いにする場合がある。前段のサニタイザで除去済みであること。
- `TsExtractor` は複数プログラムを扱えるが、前段で1サービスに絞る。
- `TsExtractor` のバージョンはMedia3 1.4〜1.6系を想定。API変更に注意。

---

### 4.5 [5] 映像デコード（MediaCodec MPEG-2）

**構成**

```kotlin
val decoder = MediaCodec.createDecoderByType("video/mpeg2")
decoder.configure(format, outputSurface, null, 0)
decoder.start()
```

- `outputSurface` はGLの`SurfaceTexture`から作る。
- `format` は `TsExtractor` の `MediaFormat`。`KEY_WIDTH`/`KEY_HEIGHT`がなければPMT/シーケンスヘッダから補う。
- 入力は`queueInputBuffer`でPESのアクセスユニットを渡す。`TsExtractor` がアクセスユニット単位に切り出している。
- 出力は`releaseOutputBuffer(index, true)`でSurfaceへ。
- 出力フレームのPTSをGLへ渡す。`SurfaceTexture.getTimestamp()`を使う。

**フレームレート**

- 1080iは59.94フィールド/秒。デコーダがフィールドごとに1フレーム出すか、フレームごとに1枚出すかは実装依存。
- Gate 1で`decodedFrames`と`format`の`KEY_FRAME_RATE`を確認する。
- フィールド出力の場合、720p30ならGLで2枚に1枚を採用（またはボブ）。
- フレーム出力の場合、そのまま720p30/60へ。

**性能**

- Gate 0のデコード単体は`281 frames / 4.813s = 58.38fps`。これは同期ループで1入力→1出力を繰り返す測定で、デコーダのパイプラインを十分に使えていない可能性がある。
- さらに、診断アプリは`SurfaceView`へプレビュー描画しており、60Hzのvsyncに律速されている可能性がある。ヘッドレス（SurfaceTexture→エンコーダ）で再測定する。
- 本実装では、入力スレッドと出力スレッドを分け、複数バッファをin-flightにする。これで再測定する。
- それでも1.2xに届かない場合、§10の代替を検討する。

**エラー**

- `MediaCodec.CodecException`、`IllegalStateException`を検知。
- デコーダが`video/mpeg2`をサポートしない場合は録画失敗（Gate 0でサポート確認済み）。
- 出力フォーマット変更（解像度変更）は通常ない。発生したら録画をpartialで終了。

---

### 4.6 [6] GLデインターレース / 720pスケール

**構成**

- `SurfaceTexture`（デコーダ出力）→ `GLES20`テクスチャ。
- `EGL14`でオフスクリーン/エンコーダ入力Surfaceに描画。
- エンコーダの`createInputSurface()`をEGLSurfaceにする。
- `EGLExt.eglPresentationTimeANDROID(display, eglSurface, ptsNs)`でPTSを設定。
- `eglSwapBuffers`でエンコーダへ1フレーム送る。

**シェーダ**

- 基本: バイリニアスケール（1440x1080 → 1280x720）。
- デインターレース:
  - まずハードウェア/デコーダの自動デインターレースを確認。
  - だめならボブ: 1フィールドを1フレームとして扱い、垂直方向に補間。720p30。
  - 画質優先なら weave/blend: 2フィールドを合成。動きに弱い。
- 色空間: BT.709。MP4の`colr` atomはMediaMuxerが書かない場合がある。iPhone/Windowsで色がおかしい場合は、エンコーダの`KEY_COLOR_STANDARD`/`KEY_COLOR_TRANSFER`を設定する。

**性能**

- GLは1フレーム5ms以内を目標。
- テクスチャは2枚（ダブルバッファ）。
- 不要な`glReadPixels`はしない。

**品質確認**

- 実写10分を録画し、以下を目視:
  - コーミング
  - ジャダー
  - 解像感
  - 色
  - 字幕の縁（字幕は焼き込まれていないが、テロップで確認）

---

### 4.7 [7] H.264エンコード

**構成**

```kotlin
val encoder = MediaCodec.createEncoderByType("video/avc")
val format = MediaFormat.createVideoFormat("video/avc", 1280, 720).apply {
    setInteger(MediaFormat.KEY_BIT_RATE, 3_000_000)
    setInteger(MediaFormat.KEY_FRAME_RATE, 30)
    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
    setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
}
encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
val inputSurface = encoder.createInputSurface()
encoder.start()
```

- 720p30 / 3Mbps / VBR / I-frame 2秒。
- プロファイルはHigh。iPhone/Windowsで再生確認。互換性優先ならBaseline。
- 出力フォーマットの`csd-0`（SPS/PPS）をMediaMuxerの映像トラックに設定。
- 出力サンプルのPTSをそのままmuxerへ。
- エンコーダの出力が遅い場合、GL側でフレームを間引く（§7）。

**Gate 0の結果**

- 合成YUV 90フレーム / 1.047s / 85.94fps。720p30なら2.86x、720p60なら1.43x。
- 実映像・Surface入力では未測定。Gate 1で確認。

---

### 4.8 [8] 音声（AACパススルー）

**構成**

- `TsExtractor` の音声トラックからAACサンプルを取得。
- デコード/再エンコードせず、MediaMuxerへ直接書く。
- `MediaFormat`:
  - `mime=audio/mp4a-latm`
  - `KEY_SAMPLE_RATE`
  - `KEY_CHANNEL_COUNT`
  - `KEY_CSD_0`（AudioSpecificConfig/ESDS）
- `csd-0` がない場合、ADTSヘッダから生成:
  - `audioObjectType`（5bit）
  - `samplingFrequencyIndex`（4bit）
  - `channelConfiguration`（4bit）
  - `GASpecificConfig`
- 音声PTSは`sampleMetadata`の`timeUs`を使う。
- 音声がない/壊れている場合:
  - 映像のみで録画を継続。
  - 状態に`audio=missing`を記録し、通知。

**注意**

- AACのサンプルレートは48kHz/44.1kHz/32kHzなど。ISDB-Tは48kHzが多い。
- 二重音声/多重音声は対象外。最初の音声PIDのみ。
- 音声のPTSが映像と大きくずれる場合、`TimestampAdjuster`で補正するか、partial終了。

---

### 4.9 [9] MediaMuxer

**構成**

```kotlin
val muxer = MediaMuxer(tempPath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
// 映像/音声のフォーマットが揃ったらaddTrack
val videoTrack = muxer.addTrack(videoFormat)
val audioTrack = muxer.addTrack(audioFormat)
muxer.start()
// writeSampleData(track, buffer, info)
muxer.stop()
muxer.release()
```

- 映像/音声の両フォーマットが揃うまで`start()`しない。最大2秒待ち、音声が来なければ映像のみで開始。
- `BufferInfo.presentationTimeUs`は単調増加にする。逆転したら補正/破棄。
- ファイルは`<id>.mp4.tmp`に書き、finalize後に`<id>.mp4`へrename。
- finalize後にSHA-256を計算し、DBへ保存。
- サムネイルは録画開始10秒付近のフレームから生成（別途`MediaMetadataRetriever`）。

**moov位置**

- MediaMuxerは`moov`を末尾に書く。
- Range再生で問題が出る場合、録画後にfaststartリマックス（`mp4parser`またはFFmpeg）。
- faststartはファイルコピーを伴うため、空き容量と保持上限に注意。

**クラッシュ時**

- `.mp4.tmp`が残る。MediaMuxerの`moov`がないため、通常は再生不可。
- 起動時に`.tmp`を検出し、状態`corrupt`としてDBに登録。必要なら手動ダウンロード用に残す（2日で削除）。
- 将来、fMP4セグメントまたは周期moovで復旧性を上げる。

---

## 5. バッファとバックプレッシャー

### 5.1 キュー

| 区間 | 方式 | 目安 | 満杯時 |
|---|---|---|---|
| HTTP → b25 | OSパイプ | 64KB | b25が読むまでブロック（短時間） |
| b25 → sanitizer | OSパイプ/リング | 1MB | 同上 |
| sanitizer → chunk writer | ファイル書き込み | 5分チャンク | 書き込み失敗ならpartial停止 |
| chunk writer → batch worker | TSチャンクリング | **2GB（約20分）** | 録画をpartial停止（TS欠落を防ぐ） |
| extractor → decoder | サンプルキュー | 2秒 | 変換を一時停止 |
| decoder → GL | Surface | 2〜3フレーム | フレームドロップ |
| GL → encoder | Surface | 2〜3フレーム | フレームドロップ |
| encoder → muxer | サンプルキュー | 2秒 | フレームドロップ/停止 |

### 5.2 原則

- **TSは5分チャンクでリングに保存する。** フルTSを1本保持しない。リングは最大2GB（約20分）。
- リングが満杯になったら、**録画をpartial停止**する。TSパケットは捨てない（MPEG-2の参照関係を壊さない）。
- **バッチワーカーはリアルタイム期限を持たない。** 変換が遅れたらリングに溜め、録画終了後/夜間にドレインする。
- **熱対策**: 80°Cで変換を一時停止、70°Cで再開。録画は継続する。停止中はリングが増えるため、リング残量を監視する。
- **出力側（映像）はフレームを間引ける。** 再エンコードなので、デコード済みフレームを捨てても、エンコード済みストリームの参照関係は壊れない。PTSのギャップで再生時間は維持される。
- **音声は捨てない。** 音声キューは小さく、通常ボトルネックにならない。
- **ドロップ率が5%を超えたら`degraded`、20%を超えたら停止。** 通知に理由を出す。
- **リング残量、チャンク数、変換進捗、温度、空き容量をメトリクスに記録。**

---

## 6. 性能予算

### 6.1 前提

- 入力: 1080i 29.97フレーム/秒、59.94フィールド/秒。
- 出力: 720p30、3Mbps。1時間で約1.35GB。
- **バッチ**: 1.12x容量でよい。60分番組を**90分以内**に変換する（余裕を含む）。リアルタイム1.2xは要求しない。

### 6.2 各段の目標

| 段 | 目標 | 根拠 |
|---|---|---|
| デコード | 67fps以上 | 59.94fps入力に12%の余裕 |
| GL | 5ms/フレーム以下 | 30fpsなら余裕 |
| エンコード | 36fps以上（27.8ms/フレーム以下） | 720p30の1.2x |
| mux | 1ms/サンプル以下 | ボトルネックにしない |
| 全体 | **1.12x**、60分番組を90分以内、ドロップ0.1%未満 | バッチGate 1 |

### 6.3 現状の測定値

| 項目 | 測定値 | 解釈 |
|---|---|---|
| MPEG-2デコード | ヘッドレス2.4x、ByteBuffer出力67.63fps | 59.94fps入力に12%の余裕。 |
| H.264エンコード | ByteBuffer 0.78ms/frame | 720p30で余裕。Surface入力は20.4fpsで不採用。 |
| 全体 | 容量1.120x、実時間0.969x、ドロップ0 | バッチなら1.12xで成立。 |

### 6.4 判定

- **バッチ方式は成立見込み**。1.12x容量、60分番組を約54分で変換（90分以内）。
- 録画と変換を同時に走らせるとCPU競合で遅れる可能性がある。リング2GBで吸収し、夜間にドレインする。
- 熱throttling時は80°Cで変換停止/70°Cで再開。リアルタイム期限がないため、遅延は許容。
- 60分超の番組は外部ストレージ対応までMVP外。
- 届かない場合の代替:
  1. mini PC（Intel N100/QSV）へ録画ホストを移す。
  2. 外部ストレージにTSを保存し、後で変換。
  3. 画質/フレームレートを下げる。

---

## 7. 録画状態機械

```text
IDLE
  │ 予約時刻 / 録画開始
  ▼
TUNING ──失敗──► RETRY ──失敗──► FAILED
  │ 成功
  ▼
WAIT_PSI ──タイムアウト──► FAILED
  │ PAT/PMT/トラック準備完了
  ▼
RECORDING ──USB切断/カード抜去/信号断/キュー溢れ/熱──► FINALIZING(PARTIAL)
  │ 終了時刻
  ▼
FINALIZING
  │ mux stop / rename / SHA-256 / thumbnail
  ▼
COMPLETED
```

- `RECORDING`中の割り込みは、まず`FINALIZING(PARTIAL)`へ。
- `FINALIZING`は最大30秒。終わらなければプロセスを再起動し、`.tmp`を`corrupt`として残す。
- 状態遷移は`events`テーブルとログに記録。
- 予約の`status`と録画の`status`を分けて持つ。

**バッチジョブの状態**:

```text
RECORDING (TSチャンク書き込み)
  │ 録画終了 / partial
  ▼
PENDING (変換待ち)
  │ BatchWorker開始
  ▼
TRANSCODING ──熱80°C──► PAUSED ──70°C──► TRANSCODING
  │ 成功
  ▼
VALIDATING (moov/duration/play)
  │ 成功
  ▼
DONE (TSチャンク削除)
  │ 失敗
  ▼
FAILED (TS保持、再試行可)
```

- 録画中から`TRANSCODING`を開始してよい（`RECORDING`と並行）。
- `PAUSED`中も録画は継続し、TSリングに溜める。
- `FAILED`は最大3回自動再試行。それでも失敗ならメール通知し、TSを保持する。

---

## 8. エラー処理

| 事象 | 検知 | 動作 | 通知 |
|---|---|---|---|
| USB切断 | HTTP EOF / `UsbDeviceDetached` | partial終了、チューナー解放 | メール |
| B-CAS抜去 | `/cards` / b25エラー | partial終了 | メール |
| 選局失敗 | HTTP 409/502 | 10秒間隔で3回再試行 | 失敗時メール |
| 信号断 | 5秒間TSパケットなし | partial終了 | メール |
| PMT更新 | サニタイザ | PIDフィルタ更新、継続 | ログのみ |
| スクランブル残 | `transport_scrambling_control` | 10パケットで失敗 | メール |
| キュー溢れ | TSリング2GB超過 | 録画partial終了、変換は継続 | メール |
| デコーダ例外 | MediaCodec | 変換をFAILED、TS保持 | メール |
| エンコーダ例外 | MediaCodec | 変換をFAILED、TS保持 | メール |
| mux失敗 | IOException | `.tmp`を削除、TS保持 | メール |
| ディスク不足 | 残量 < 1GB | 古い未ダウンロードを削除、それでも不足なら停止 | メール |
| 熱 | 80°C超 | 変換をPAUSED、70°Cで再開 | ログ/メール |
| 熱 | 85°C超 | 録画を安全に停止 | メール |
| 停電/再起動 | 起動時に`.tmp`/TSチャンク | `.tmp`をcorrupt登録、TSから再変換 | メール |

---

## 9. メトリクス / ログ

### 9.1 メトリクス（1秒ごと）

- `input_bytes`
- `b25_out_bytes`
- `sanitized_bytes`
- `video_samples`
- `decoded_frames`
- `encoded_frames`
- `dropped_frames`
- `queue_depth_bytes` / `ring_bytes`
- `chunks_written` / `chunks_deleted`
- `transcode_progress` / `transcode_fps`
- `decode_ms_avg`
- `gl_ms_avg`
- `encode_ms_avg`
- `mux_ms_avg`
- `cpu_percent`
- `temperature_c`
- `free_bytes`
- `speed_ratio`（変換済みコンテンツ秒 / 経過秒。バッチの目安）

### 9.2 ログ

- リングバッファ（アプリ内64KB×5）。
- 重要イベントは`events`テーブルへ。
- B-CAS APDU、鍵、セッショントークン、ダウンロードチケットはログに出さない。
- `b25`のstderrはエラー行のみ。カード情報はマスク。
- PWAの`/api/v1/logs`は認証必須、末尾200行のみ。

---

## 10. Gate 1で確認する性能試験

1. **デコード単体（パイプライン化）**: 10分の実TSで、72フィールド/秒以上、ドロップ0.1%未満。
2. **デコード+GL**: 72フィールド/秒以上、GL 5ms/フレーム以下。
3. **デコード+GL+エンコード**: 36fps以上（720p30）、A/V同期±100ms。
4. **10分録画+バッチ**: リング2GB未満、20分以内に変換、MP4再生可。
5. **60分録画+バッチ**: 90分以内に変換、ピーク6.5GB未満、空き1GB以上、熱85°C未満、MP4再生/シーク可。
6. **720p60**: バッチ余裕があれば。必須ではない。
7. **音声**: AACがMP4で再生、同期維持。
8. **faststart**: iPhone/Windowsの初回再生/シーク。

詳細は`docs/TEST_PLAN.md`。

---

## 11. 実装順序

1. `TsSanitizer` のストリーミング版 + 単体テスト。
2. `ProcessSupervisor`（coaxd/pcsc/b25）。
3. **TSチャンクライター**（5分、リング2GB、空き容量監視）。
4. **バッチジョブキュー**（PENDING/TRANSCODING/PAUSED/DONE/FAILED、再試行）。
5. `TsExtractor` + ブロッキング`DataReader` + サンプルキュー。
6. デコード→GL→エンコード→muxの最小パイプライン（10分）。
7. メトリクスと状態機械。
8. 失敗処理/再試行/partial。
9. 60分/熱/再起動試験。
8. Gate 1判定。

PWA/予約/スキャンは、Gate 1の性能合格後に着手する。先にUIを作っても、録画が成立しなければ無駄になる。

---

## 12. 未決事項

1. デコーダがフィールド出力かフレーム出力か。フレーム出力に設定できるか。
2. 720p30か720p60か。
3. デインターレース方式（ハードウェア/ボブ/ブレンド）。
4. faststartを録画後に行うか（mp4parser/FFmpeg）。
5. Gate 1不合格時の代替（mini PC/オフライン変換/画質低減）。
6. 音声`csd-0`の生成方法。
7. MP4クラッシュ時の復旧方針（fMP4へ行くか）。

---

## 13. 参照

- `docs/CECH-ZD1_TT01_DVR_Design.md` v1.5
- `docs/TEST_PLAN.md`
- `docs/OPERATIONS.md`
- `docs/PROGRESS.md`
- `third_party/coax-main/internal/coaxd/host/server/stream.go`
- `third_party/libaribb25-master/aribb25/td.c`
