# Independent QPACK (ls-qpack via aioquic's pylsqpack) oracle for differential fuzzing.
# See qpack-diff-server.py for the rationale; run via run-qpack-diff.sh.
FROM python:3.12-slim@sha256:d348349087e79cfc52b4a3eda389c62ff9cee8f71f01cafb9e0f4e3e7eb70c14

# pylsqpack is the binding to ls-qpack — a QPACK implementation independent of ours.
# Each package and what it needs, at the version and hash requirements.txt names (made from requirements.in; dependabot moves it).
COPY requirements.txt /tmp/requirements.txt
RUN pip install --no-cache-dir --require-hashes -r /tmp/requirements.txt

WORKDIR /app
COPY qpack-diff-server.py .

# Plain TCP/HTTP line protocol (not QUIC) — publish 4434/tcp when running (see run-qpack-diff.sh).
EXPOSE 4434/tcp

ENV QPACK_DIFF_HOST=0.0.0.0 \
    QPACK_DIFF_PORT=4434

CMD ["python", "qpack-diff-server.py"]
