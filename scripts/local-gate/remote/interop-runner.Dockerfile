# The quic-interop-runner and a tshark that follows a rebound path, in an image of our own, so the Linux docker host
# needs no package installed and no kernel module loaded by us. The runner drives the host's docker through its socket
# (see interop-run.sh); every path it hands docker is mounted at the same place in this container and on the host.
FROM docker:28-cli AS dockercli
FROM ubuntu:24.04
ARG RUNNER_SHA
ENV DEBIAN_FRONTEND=noninteractive
RUN apt-get update \
 && apt-get install -y --no-install-recommends python3 python3-pip git jq ca-certificates curl rsync iproute2 \
 && rm -rf /var/lib/apt/lists/*
COPY --from=dockercli /usr/local/bin/docker /usr/local/bin/docker
COPY --from=dockercli /usr/local/libexec/docker/cli-plugins/docker-compose /usr/local/libexec/docker/cli-plugins/docker-compose
# The wireshark-dev PPA's tshark (.github/scripts/fetch-ppa-tshark.sh): Ubuntu's own 4.2 cannot follow a rebound path.
COPY tshark-debs /tmp/tshark-debs
RUN echo "wireshark-common wireshark-common/install-setuid boolean false" | debconf-set-selections \
 && apt-get update && apt-get install -y /tmp/tshark-debs/*.deb && rm -rf /var/lib/apt/lists/* /tmp/tshark-debs
RUN git clone https://github.com/quic-interop/quic-interop-runner.git /opt/runner \
 && git -C /opt/runner checkout --quiet "$RUNNER_SHA" \
 && pip install --break-system-packages -r /opt/runner/requirements.txt
COPY patch-pyshark-reap.py /tmp/patch-pyshark-reap.py
RUN python3 -I /tmp/patch-pyshark-reap.py
