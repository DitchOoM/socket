import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.apple

/** What an app writes in its shared Apple source set, which sees only what the packages say there. */
fun appleNetworks(): NetworkMonitor = NetworkMonitor.apple()
