# Nemotron ASR sidecar

Both live and full-channel recognition use NVIDIA Nemotron 3.5 ASR Streaming 0.6B,
the official multilingual Q8 GGUF. The default language hint is `ru-RU`; an
operator can set `NEMOTRON_ASR_LANGUAGE=auto` for the HTTP full pass (the live
client sends its own language hint). Recognition does not send audio to the
internet. On first startup only, the container fetches the pinned 742 MB model
and checks its SHA-256. Persist `/models` or mount a verified GGUF and supply
`NEMOTRON_ASR_MODEL_PATH`. See [model card and license](https://huggingface.co/nvidia/nemotron-3.5-asr-streaming-0.6b).

- **Native runtime:** [NVIDIA NeMo-Speech.cpp](https://github.com/NVIDIA/NeMo-Speech.cpp/tree/745f1fc2bcee76df5a1640a3a924280d5cb461d6).
  One process loads a single model. Streams have independent caches; the 160 ms
  chunk and one block of right context avoid running inference repeatedly on the
  same growing window. The adapter exposes current partial text and actual word
  timings from the native decoder on finals; partial text can have no timings.
- **Batch:** `POST /transcribe-json` accepts raw PCM16LE mono at 16 kHz, wraps
  it as WAV, calls native ASR on the full supplied channel, and returns
  `{"text":"…","words":[{"word":"…","start":0.1,"end":0.2,"confidence":0.9}]}`.
  Times are seconds relative to the channel start; confidence comes from the
  decoder, not a calibrated probability. `/transcribe` returns plain text.
  `/transcribe-json-vad` is a compatibility alias, not a separate VAD model.
- **Live:** `/v1/audio/transcriptions/realtime` relays native WebSocket events.
  Send `session.update`, PCM16 frames, and `input_audio_buffer.commit` at EOF.
  Use the full `transcript` field rather than concatenating `delta`.
- **Health:** `GET /health` (or `/`) is 503 until native `/ready` succeeds.
- **CPU:** default build is AVX2/FMA on amd64 (Broadwell and later supported
  generations); build with `--build-arg NEMO_CPU_AVX2=OFF` for older x86.
  `NEMOTRON_ASR_THREADS=8` is a starting point, not a benchmark result.
- **AMD:** target `amd` uses Mesa RADV/Vulkan with CPU support for work the
  GPU backend does not execute. Requires native Linux AMDGPU and a single
  mapped `NEMOTRON_AMD_RENDER_NODE` render node. Startup refuses to use Vulkan
  if that node is not AMDGPU or reports over 4 GiB visible VRAM. See deployment
  docs for host-wide cap and operational caveats. Docker memory limits do not
  set the AMD VRAM cap.

Run adapter-only tests with `python -m pip install aiohttp==3.13.3` in a
virtual environment and `python -m unittest -v` in this directory. After
launching the local image and mapping port 9000 on localhost, run
`python smoke.py path/to/16k-mono.wav --expect "known words"` to check the
real model, REST word timings, partials, realtime finals, and rejection of
3 seconds of digital silence and deterministic white noise. For a fixture with
a long pause, add `--require-automatic-final` to verify endpointing before commit. Use synthetic
or authorized audio, not an actual interview for routine regression testing.
