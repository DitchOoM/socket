# The quic-interop-runner and a tshark that follows a rebound path, in an image of our own, so the Linux docker host
# needs no package installed and no kernel module loaded by us. The runner drives the host's docker through its socket
# (see interop-run.sh); every path it hands docker is mounted at the same place in this container and on the host.
FROM docker:28-cli@sha256:625d9431a9f54c5a2bc90f24f0e1c3d55b1349fd857dd85035f98c2c9acbdd4d AS dockercli
FROM ubuntu:24.04@sha256:541f4bc68ba6724c7bbf055e3f8e9fd1be134f690a5521a22e7904249ed82f09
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
# The vendored runner (test-harness/quic-interop/runner): its repository went private on 2026-12-12.
COPY runner /opt/runner
# What the runner asks for, at the versions and hashes test-harness/quic-interop/requirements.txt names.
COPY requirements.txt /tmp/requirements.txt
RUN pip install --break-system-packages --require-hashes -r /tmp/requirements.txt
COPY patch-pyshark-reap.py /tmp/patch-pyshark-reap.py
RUN python3 -I /tmp/patch-pyshark-reap.py
