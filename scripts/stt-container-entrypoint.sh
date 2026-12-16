#!/bin/sh
set -eu
if [ "${DIARIZATION_NEMOTRON_GPU:--1}" != -1 ]; then
    sh /usr/local/bin/check-amd-vram
fi
exec java -Xmx2g -jar /opt/stt/app.jar "$@"
