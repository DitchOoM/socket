package com.ditchoom.io

import com.ditchoom.outcome.Value

/** The hard limit of `RLIMIT_NOFILE`: the most the soft limit can be raised to without privilege. */
sealed interface DescriptorCeiling {
    /** At most [descriptors]. */
    @Value
    class Bounded(
        val descriptors: Long,
    ) : DescriptorCeiling

    /** No hard limit (`RLIM_INFINITY`). */
    data object Unlimited : DescriptorCeiling

    /** The platform does not expose it here. */
    data object Unreadable : DescriptorCeiling
}

/** The soft and hard limits of the process, as the platform reports them. */
@Value
class DescriptorLimits
    @InternalIoApi
    constructor(
        val soft: DescriptorLimit,
        val hard: DescriptorCeiling,
    )

/** What this process's bind-time raise of the soft limit came to. */
sealed interface DescriptorRaise {
    /** The soft limit was raised from [from] to [to] descriptors. */
    @Value
    class Raised(
        val from: Long,
        val to: Long,
    ) : DescriptorRaise

    /** The soft limit already was as high as it may go, [descriptors]. */
    @Value
    class AtCeiling(
        val descriptors: Long,
    ) : DescriptorRaise

    /** The config's policy is [DescriptorLimitPolicy.LeaveAsIs]. */
    data object Declined : DescriptorRaise

    /** This platform's runtime sets the limit itself (the JVM) or has none to set (Node, a browser). */
    data object NotOurs : DescriptorRaise

    /** The platform refused to set the limit: [errno] is its error number. */
    @Value
    class Refused(
        val errno: Int,
    ) : DescriptorRaise
}

/** The highest soft limit a hard limit of [hard] allows, [cap] where it is unlimited or above the platform's own cap. */
internal fun raisedSoftLimit(
    soft: Long,
    hard: DescriptorCeiling,
    cap: Long,
): Long? {
    val most =
        when (hard) {
            is DescriptorCeiling.Bounded -> minOf(hard.descriptors, cap)
            DescriptorCeiling.Unlimited -> cap
            DescriptorCeiling.Unreadable -> return null
        }
    return if (most > soft) most else null
}

/** Raises the soft limit to the highest the hard limit and the platform allow; never lowers it. Where the platform does so. */
@InternalIoApi
expect fun raiseDescriptorLimit(): DescriptorRaise

/** The hard limit of `RLIMIT_NOFILE`, read without opening a descriptor where the platform allows. */
@InternalIoApi
expect fun readDescriptorCeiling(): DescriptorCeiling
