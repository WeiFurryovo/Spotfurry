FROM ubuntu:24.04

ENV DEBIAN_FRONTEND=noninteractive

RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        ca-certificates \
        curl \
        ffmpeg \
        libatomic1 \
        pulseaudio \
        pulseaudio-utils \
        python3 \
        python3-aiohttp \
        tar \
    && rm -rf /var/lib/apt/lists/*

RUN useradd --create-home --shell /bin/bash --uid 10001 soloist \
    && mkdir -p /app /data/bin /data/soloist /data/cache /tmp/pulse-runtime /home/soloist/.config/pulse \
    && chown -R soloist:soloist /app /data /tmp/pulse-runtime /home/soloist

WORKDIR /app

COPY default.pa /app/default.pa
COPY bridge.py /app/bridge.py
COPY entrypoint.sh /app/entrypoint.sh
COPY update-soloist.sh /app/update-soloist.sh

RUN chmod +x /app/entrypoint.sh /app/update-soloist.sh \
    && chown -R soloist:soloist /app

# Entrypoint starts as root only long enough to fix ownership on host bind mounts
# under /data, then drops permanently to uid 10001 (soloist) via setpriv.
ENV HOME=/home/soloist \
    PYTHONUNBUFFERED=1 \
    XDG_RUNTIME_DIR=/tmp/pulse-runtime \
    PULSE_SERVER=unix:/tmp/pulse-runtime/pulse/native \
    SOLOIST_DATA_DIR=/data/soloist \
    SOLOIST_CACHE_DIR=/data/cache \
    SOLOIST_BIN=/data/bin/soloist \
    SOLOIST_WS_HOST=127.0.0.1 \
    SOLOIST_WS_PORT=9090 \
    BRIDGE_HOST=0.0.0.0 \
    BRIDGE_PORT=8787 \
    PULSE_MONITOR_SOURCE=spotfurry.monitor \
    STREAM_FORMAT=mp3 \
    STREAM_BITRATE_KBPS=192 \
    AUTO_PAUSE_DELAY_SEC=20

EXPOSE 8787

ENTRYPOINT ["/app/entrypoint.sh"]
CMD ["serve"]
