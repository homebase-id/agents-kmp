#!/bin/sh
# usage: whisper-server.sh <port>   (agent.conf: callTranscribeServer=/path/to/whisper-server.sh, callTranscribe=http://127.0.0.1:<port>)
# Runs whisper.cpp's whisper-server on 127.0.0.1:<port> with the model loaded once; the agent starts it and keeps it running.
# Env: WHISPER_SERVER_BIN (default: whisper-server on PATH), WHISPER_MODEL (default ~/.local/share/whisper.cpp/ggml-base.bin),
#      WHISPER_THREADS (default 4), WHISPER_LANG (default auto). Same model and knobs as transcribe.sh.
set -eu
port="${1:?usage: whisper-server.sh <port>}"
bin="${WHISPER_SERVER_BIN:-$(command -v whisper-server || true)}"
model="${WHISPER_MODEL:-$HOME/.local/share/whisper.cpp/ggml-base.bin}"
[ -n "$bin" ] || { echo "whisper-server.sh: whisper-server not found (set WHISPER_SERVER_BIN)" >&2; exit 1; }
[ -r "$model" ] || { echo "whisper-server.sh: model not found: $model (set WHISPER_MODEL)" >&2; exit 1; }
exec "$bin" -m "$model" -l "${WHISPER_LANG:-auto}" -t "${WHISPER_THREADS:-4}" -nt --host 127.0.0.1 --port "$port"
