FROM debian:trixie-slim AS build
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates git cmake ninja-build g++ pkg-config libvulkan-dev glslc spirv-headers && rm -rf /var/lib/apt/lists/*
ARG NEMO_SPEECH_REV=745f1fc2bcee76df5a1640a3a924280d5cb461d6
RUN git init /src && git -C /src remote add origin https://github.com/NVIDIA/NeMo-Speech.cpp.git && \
    git -C /src fetch --depth 1 origin "$NEMO_SPEECH_REV" && git -C /src checkout --detach FETCH_HEAD && \
    git -C /src submodule update --init --depth 1 llama.cpp third_party/cpp-httplib
WORKDIR /src
# Native delta can represent a replacement, not only a suffix.
RUN grep -F 'partial_transcript = alternative.transcript;' server/http/http_server.cpp && \
    sed -i '/partial_transcript = alternative.transcript;/a\                    event["transcript"] = alternative.transcript;' server/http/http_server.cpp && \
    grep -F 'if (result.is_final && options.needs_word_timings())' server/http/http_server.cpp && \
    sed -i 's/if (result.is_final \&\& options.needs_word_timings())/if (options.needs_word_timings())/' server/http/http_server.cpp

RUN apt-get update && apt-get install -y --no-install-recommends libsentencepiece-dev && rm -rf /var/lib/apt/lists/*

FROM build AS build-cpu
ARG NEMO_CPU_AVX2=ON
RUN cmake -S . -B /build -G Ninja -DCMAKE_BUILD_TYPE=Release -DCMAKE_INSTALL_PREFIX=/opt/nemo \
    -DNEMO_SPEECH_BUILD_HTTP=ON -DNEMO_SPEECH_BUILD_DIAR=OFF -DNEMO_SPEECH_BUILD_TTS=OFF -DNEMO_SPEECH_BUILD_MIC_CAPTURE=OFF \
    -DGGML_NATIVE=OFF -DGGML_AVX512=OFF -DGGML_AVX2=$NEMO_CPU_AVX2 -DGGML_AVX=$NEMO_CPU_AVX2 -DGGML_FMA=$NEMO_CPU_AVX2 -DGGML_F16C=$NEMO_CPU_AVX2 -DGGML_BMI2=$NEMO_CPU_AVX2 && \
    cmake --build /build --parallel 4 && cmake --install /build

FROM build AS build-amd
RUN cmake -S . -B /build -G Ninja -DCMAKE_BUILD_TYPE=Release -DCMAKE_INSTALL_PREFIX=/opt/nemo \
    -DNEMO_SPEECH_BUILD_HTTP=ON -DNEMO_SPEECH_BUILD_DIAR=OFF -DNEMO_SPEECH_BUILD_TTS=OFF -DNEMO_SPEECH_BUILD_MIC_CAPTURE=OFF \
    -DGGML_NATIVE=OFF -DGGML_AVX512=OFF -DGGML_VULKAN=ON && \
    cmake --build /build --parallel 4 && cmake --install /build

FROM python:3.13-slim-trixie AS runtime
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates libgomp1 libsndfile1 libsentencepiece0 && rm -rf /var/lib/apt/lists/* && \
    pip install --no-cache-dir aiohttp==3.13.3 && mkdir /models
WORKDIR /app
COPY server.py /app/
ENV LD_LIBRARY_PATH=/opt/nemo/lib PATH=/opt/nemo/bin:$PATH NEMOTRON_ASR_DEVICE=cpu
EXPOSE 9000
HEALTHCHECK --start-period=20m --interval=10s --timeout=5s CMD ["python", "-c", "import urllib.request; urllib.request.urlopen('http://127.0.0.1:9000/health', timeout=3).close()"]
ENTRYPOINT ["python", "/app/server.py"]

FROM runtime AS amd
COPY --from=build-amd /opt/nemo /opt/nemo
RUN apt-get update && apt-get install -y --no-install-recommends mesa-vulkan-drivers libvulkan1 && rm -rf /var/lib/apt/lists/*
ENV NEMOTRON_ASR_DEVICE=vulkan VK_DRIVER_FILES=/usr/share/vulkan/icd.d/radeon_icd.json

FROM runtime AS cpu
COPY --from=build-cpu /opt/nemo /opt/nemo
