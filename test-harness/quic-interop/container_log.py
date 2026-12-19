"""The complete stdout and stderr of a stopped container, read from Docker after `docker compose up` returned.

`docker compose up --abort-on-container-exit` streams every container's output into the runner's output.txt, and stops following the
moment the first container exits. A line a container wrote in the last milliseconds before that (nginx logs "quic no available
client ids for new path" about 30 ms before our client gives up) can be missing from the stream, though Docker kept it. The
stopped container still exists, so its whole log is read from Docker itself and kept as <endpoint log dir>/container.log.
"""
import subprocess


def container_id(container, docker="docker"):
    """The id of the (stopped) container whose name is [container], or None."""
    r = subprocess.run(
        [docker, "ps", "-a", "--format", "{{.ID}} {{.Names}}"],
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
    )
    if r.returncode != 0:
        return None
    for line in r.stdout.decode("utf-8", errors="replace").splitlines():
        parts = line.split()
        if len(parts) == 2 and parts[1] == container:
            return parts[0]
    return None


def save(container, log_dir, docker="docker"):
    """Writes <log_dir>/container.log with everything [container] wrote; returns an error text, or None when it is written."""
    found = container_id(container, docker)
    if found is None:
        return f"no container named {container}"
    r = subprocess.run([docker, "logs", found], stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    if r.returncode != 0:
        return f"docker logs {found} failed: {r.stdout.decode('utf-8', errors='replace')}"
    with open(log_dir + "/container.log", "wb") as f:
        f.write(r.stdout)
    return None
