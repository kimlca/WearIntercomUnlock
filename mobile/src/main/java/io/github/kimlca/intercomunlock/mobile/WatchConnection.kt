package io.github.kimlca.intercomunlock.mobile

import android.content.Context
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import io.github.kimlca.intercomunlock.wear.WearProtocol
import kotlinx.coroutines.tasks.await

/** Finding the watch over the Data Layer; shared by pairing, tests and updates. */
object WatchConnection {
    /**
     * The reachable watch with our app installed (prefers a directly connected one), and whether
     * it was found by its capability. Falls back to the directly connected node: if the watch
     * does not announce the capability (e.g. resource stripped, Play services not yet synced),
     * messages still reach our app there, and other nodes simply drop them.
     */
    suspend fun find(context: Context): Pair<Node, Boolean>? {
        val byCapability = runCatching {
            Wearable.getCapabilityClient(context)
                .getCapability(WearProtocol.CAPABILITY_WATCH, CapabilityClient.FILTER_REACHABLE).await().nodes
        }.getOrNull().orEmpty()
        (byCapability.firstOrNull { it.isNearby } ?: byCapability.firstOrNull())?.let { return it to true }
        val connected = runCatching { Wearable.getNodeClient(context).connectedNodes.await() }.getOrNull().orEmpty()
        return connected.firstOrNull { it.isNearby }?.let { it to false }
    }
}
