FROM debian:trixie-slim AS native
ARG WHISPER_CPP_REV=96ec4d9823e9d0211944172da35f9f29134af990
RUN apt-get update && apt-get install -y --no-install-recommends \
    ca-certificates git cmake ninja-build g++ pkg-config libvulkan-dev glslc spirv-headers \
    && rm -rf /var/lib/apt/lists/*
RUN git init /src && git -C /src remote add origin https://github.com/ggml-org/whisper.cpp.git \
    && git -C /src fetch --depth 1 origin "$WHISPER_CPP_REV" && git -C /src checkout --detach FETCH_HEAD
RUN cmake -S /src -B /build -G Ninja -DCMAKE_BUILD_TYPE=Release -DCMAKE_INSTALL_PREFIX=/opt/whisper \
    -DGGML_NATIVE=OFF -DGGML_AVX512=OFF -DGGML_VULKAN=ON -DWHISPER_BUILD_TESTS=OFF \
    -DWHISPER_BUILD_EXAMPLES=ON -DWHISPER_BUILD_SERVER=ON \
    && cmake --build /build --parallel 4 --target whisper-server \
    && mkdir -p /opt/whisper/bin /opt/whisper/lib \
    && cp /build/bin/whisper-server /opt/whisper/bin/ \
    && find /build -name '*.so*' -exec cp -a {} /opt/whisper/lib/ \; \
    && rm -rf /build

FROM python:3.12-slim-trixie AS convert
ARG OPENAI_WHISPER_REV=86098128c0b4f24f0e2aa2994de830614b474227
ENV HF_HUB_DISABLE_XET=1 HF_HUB_DOWNLOAD_TIMEOUT=180
ARG WHISPER_MODEL_REV=bf64d2a976a268e35041f74233f889f951f0f676
RUN pip install --no-cache-dir --index-url https://download.pytorch.org/whl/cpu torch==2.8.0 \
    && pip install --no-cache-dir transformers==4.56.2 huggingface_hub==0.35.3 safetensors==0.6.2
COPY --from=native /src/models/convert-h5-to-ggml.py /opt/convert.py
COPY convert_model.py /opt/convert_model.py
RUN --mount=type=cache,target=/root/.cache/huggingface \
    python /opt/convert_model.py "$WHISPER_MODEL_REV" "$OPENAI_WHISPER_REV"

FROM python:3.12-slim-trixie
RUN apt-get update && apt-get install -y --no-install-recommends \
    ca-certificates libgomp1 libvulkan1 mesa-vulkan-drivers \
    && test -r /usr/share/vulkan/icd.d/radeon_icd.json \
    && rm -rf /var/lib/apt/lists/*
COPY --from=native /opt/whisper /opt/whisper
COPY --from=convert /result/ggml-model.bin /opt/whisper/model.bin
COPY server.py /opt/whisper/server.py
ENV LD_LIBRARY_PATH=/opt/whisper/lib VK_DRIVER_FILES=/usr/share/vulkan/icd.d/radeon_icd.json
USER 10001:10001
EXPOSE 9004
HEALTHCHECK --start-period=90s --interval=10s --timeout=5s CMD ["python", "-c", "import urllib.request; urllib.request.urlopen('http://127.0.0.1:9004/health',timeout=3).close()"]
ENTRYPOINT ["python", "/opt/whisper/server.py"]
