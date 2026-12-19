package com.ditchoom.transport

/**
 * Native Linux sockets run on io_uring and the kernel gave this process no ring: [errno] is the kernel's
 * answer. The usual causes are a container seccomp profile that blocks io_uring (Docker 25+ and Kubernetes
 * `RuntimeDefault`), the `kernel.io_uring_disabled` sysctl, or a kernel older than 5.1.
 */
class IoUringUnavailableException(
    val errno: Int,
) : RuntimeException("") {
    override val message: String get() = "io_uring is unavailable (errno=$errno)"
}
