FROM python:3.13-slim-trixie AS runtime
ARG TARGETARCH
ARG NEMO_DIAR_BACKEND=vulkan
RUN apt-get update && apt-get install -y --no-install-recommends curl ca-certificates libarchive-tools libatomic1 && \
    if [ "$NEMO_DIAR_BACKEND" = vulkan ]; then apt-get install -y --no-install-recommends libvulkan1 mesa-vulkan-drivers; fi && \
    rm -rf /var/lib/apt/lists/* && pip install --no-cache-dir aiohttp==3.13.3
COPY scripts/download-verified-artifact.sh /usr/local/bin/download-verified-artifact
COPY scripts/check-amd-vram.sh /usr/local/bin/check-amd-vram
RUN --mount=type=cache,id=stt-downloads-${TARGETARCH},target=/var/cache/stt-downloads,sharing=locked \
    set -eu; \
    case "$NEMO_DIAR_BACKEND:$TARGETARCH" in \
      vulkan:amd64) arch=x86_64; sha=2a8b2ca4610b6ea5d659ba10794526f6e5a77fb1623d52c35272a9fd1f74abac; test -r /usr/share/vulkan/icd.d/radeon_icd.json ;; \
      cpu:amd64) arch=x86_64; sha=255f12b722ab15b2a38a51cf125d56e3fa97058b528f7e895b39d6a473deb06e ;; \
      cpu:arm64) arch=aarch64; sha=56858eaf50d19b05902c043f65d0057352bdc107ae380c41053bfbddfc204bf1 ;; \
      *) echo "Unsupported diarization backend: $NEMO_DIAR_BACKEND/$TARGETARCH" >&2; exit 1 ;; \
    esac; \
    sh /usr/local/bin/download-verified-artifact "https://github.com/NVIDIA/NeMo-Speech.cpp/releases/download/v0.3.0/nemo-speech-0.3.0-linux-${arch}-${NEMO_DIAR_BACKEND}.tar.gz" /tmp/nemo.tar.gz "$sha"; \
    mkdir /opt/nemo; bsdtar -xzf /tmp/nemo.tar.gz -C /opt/nemo --strip-components=1; rm /tmp/nemo.tar.gz; \
    sh /usr/local/bin/download-verified-artifact 'https://huggingface.co/nvidia/Nemotron-3-Diarization/resolve/f667ed73aee57d40cc39428eb768b4fd87a0a29e/Nemotron-3-Diarization.q8_0.gguf' /opt/models/model.gguf 08456d9e22cd9a323c0364d98375f3746d6e68507ebb705cd46438c534c7a3a1
ENV NEMOTRON_DIAR_DEVICE=${NEMO_DIAR_BACKEND} NEMO_DIAR_COMPILED_BACKEND=${NEMO_DIAR_BACKEND} \
    VK_DRIVER_FILES=/usr/share/vulkan/icd.d/radeon_icd.json LD_LIBRARY_PATH=/opt/nemo/lib PYTHONUNBUFFERED=1
COPY stt-service/nemotron-diar/server.py /app/server.py
USER 10001:10001
EXPOSE 9002
HEALTHCHECK --start-period=60s --interval=10s --timeout=5s CMD ["python", "-c", "import urllib.request; urllib.request.urlopen('http://127.0.0.1:9002/health', timeout=3).close()"]
ENTRYPOINT ["python", "/app/server.py"]
