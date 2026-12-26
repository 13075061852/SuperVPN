package app.supervpn.android.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/** Downloads overlap. Each save needs to merge with the last committed library snapshot. */
internal suspend fun refreshSubscriptions(
    sources: List<Subscription>,
    fetch: (Subscription) -> SubscriptionFetchPayload,
    save: suspend (Subscription, ImportPlan) -> Boolean,
    onResult: (Subscription, String?) -> Unit,
) = coroutineScope {
    // Bound in-flight parsed subscriptions as well as network requests on smaller phones.
    val slots = Semaphore(8)
    val writes = Mutex()
    val updatedAt = System.currentTimeMillis()
    for (source in sources.distinctBy { it.id }) launch {
        slots.withPermit {
            val error = try {
                val plan = runInterruptible(Dispatchers.IO) {
                    val payload = fetch(source)
                    val parsed = SubscriptionFetcher.parse(payload.body)
                    val updated = source.copy(
                        updatedAt = updatedAt,
                        count = parsed.nodes.size,
                        usage = payload.usage.withFallback(parsed.usage).retainMissing(source.usage),
                    )
                    ImportPlan(updated, parsed.nodes, parsed.skipped)
                }
                writes.withLock {
                    currentCoroutineContext().ensureActive()
                    if (save(source, plan)) null else "更新未保存，原节点已保留"
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // Do not surface arbitrary parser output or remote content.
                val reason = (failure as? SubscriptionException)?.message
                when {
                    reason?.startsWith("订阅服务器证书验证失败") == true -> safeMessage(reason)
                    reason?.matches(Regex("订阅服务器返回 HTTP [0-9]{3}")) == true -> reason
                    else -> "更新失败，请检查网络和订阅地址"
                }
            }
            currentCoroutineContext().ensureActive()
            onResult(source, error)
        }
    }
}
