# Third-party HTTP/3 server (aioquic + lsqpack) for QPACK eviction interop testing.
# See server.py for the rationale; run via run-server.sh.
FROM python:3.12-slim@sha256:d348349087e79cfc52b4a3eda389c62ff9cee8f71f01cafb9e0f4e3e7eb70c14

# aioquic pulls in `cryptography` (used for the self-signed cert) and the lsqpack QPACK codec.
# Each package and what it needs, at the version and hash requirements.txt names (made from requirements.in; dependabot moves it).
COPY requirements.txt /tmp/requirements.txt
RUN pip install --no-cache-dir --require-hashes -r /tmp/requirements.txt

WORKDIR /app
COPY server.py .

# QUIC is UDP. Publish 4433/udp when running (see run-server.sh).
EXPOSE 4433/udp

ENV HTTP3_HOST=0.0.0.0 \
    HTTP3_PORT=4433 \
    QPACK_MAX_TABLE_CAPACITY=4096 \
    QPACK_BLOCKED_STREAMS=16

CMD ["python", "server.py"]
