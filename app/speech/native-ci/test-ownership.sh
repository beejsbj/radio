#!/usr/bin/env bash
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
cd "$1/speech-core"
c++ -std=c++17 -pthread -DRADIO_TEST_BEFORE_SNAPSHOT -Iinclude "$here/ownership.cpp" \
    src/pipeline/{voice_pipeline,turn_detector,conversation_context,speech_queue}.cpp \
    src/vad/streaming_vad.cpp src/audio/{pcm_codec,resampler}.cpp \
    src/tools/{tool_executor,tool_registry}.cpp -o ../ownership
timeout 20 ../ownership
