package dev.ma3d.core

/**
 * Typed event channels with priority, filtering, deferral and replay.
 *
 * The plain [EventBus] routes by class; this layer adds what gameplay code
 * actually needs: per-channel type safety ([EventChannel]), handler
 * priorities with stable ordering, one-shot and filtered subscriptions,
 * deferred dispatch at a deterministic point in the frame, and a bounded
 * replay buffer so late subscribers (UI, achievements) can catch up.
 * Dispatch order is fully deterministic: priority descending, then
 * subscription order. Handlers may subscribe/unsubscribe during dispatch;
 * changes take effect from the next dispatch (snapshot semantics).
 */
public class EventChannel<T : Any>(
    public val name: String,
    public val replayCapacity: Int = 0,
) {
    init {
        require(name.isNotBlank()) { "channel name must not be blank" }
        require(replayCapacity >= 0) { "replayCapacity must be >= 0" }
    }

    private class Handler<T>(
        val id: Long,
        val priority: Int,
        val once: Boolean,
        val filter: (T) -> Boolean,
        val callback: (T) -> Unit,
    )

    private val handlers: MutableList<Handler<T>> = mutableListOf()
    private val replayBuffer: ArrayDeque<T> = ArrayDeque()
    private var nextHandlerId: Long = 0L

    public var publishedCount: Long = 0L
        private set

    public var deliveredCount: Long = 0L
        private set

    public val subscriberCount: Int get() = handlers.size

    public class Subscription internal constructor(
        private val unsubscribeAction: () -> Unit,
    ) {
        private var active: Boolean = true

        public val isActive: Boolean get() = active

        public fun unsubscribe() {
            if (!active) return
            active = false
            unsubscribeAction()
        }
    }

    public fun subscribe(
        priority: Int = 0,
        handler: (T) -> Unit,
    ): Subscription = addHandler(priority, once = false, filter = { true }, handler)

    /** Handler that unsubscribes itself after its first matching event. */
    public fun subscribeOnce(
        priority: Int = 0,
        handler: (T) -> Unit,
    ): Subscription = addHandler(priority, once = true, filter = { true }, handler)

    public fun subscribeFiltered(
        priority: Int = 0,
        filter: (T) -> Boolean,
        handler: (T) -> Unit,
    ): Subscription = addHandler(priority, once = false, filter = filter, handler)

    /**
     * Subscribes and immediately replays buffered events (oldest first)
     * before any new event is delivered to this handler.
     */
    public fun subscribeWithReplay(
        priority: Int = 0,
        handler: (T) -> Unit,
    ): Subscription {
        val subscription = subscribe(priority, handler)
        for (event in replayBuffer.toList()) {
            handler(event)
            deliveredCount++
        }
        return subscription
    }

    private fun addHandler(
        priority: Int,
        once: Boolean,
        filter: (T) -> Boolean,
        handler: (T) -> Unit,
    ): Subscription {
        val entry = Handler(nextHandlerId++, priority, once, filter, handler)
        handlers.add(entry)
        return Subscription { handlers.remove(entry) }
    }

    /**
     * Delivers [event] synchronously in deterministic order.
     * Returns how many handlers received it. A throwing handler does not stop
     * delivery to the rest; the first failure is rethrown afterwards.
     */
    public fun publish(event: T): Int {
        publishedCount++
        if (replayCapacity > 0) {
            replayBuffer.addLast(event)
            while (replayBuffer.size > replayCapacity) replayBuffer.removeFirst()
        }
        val snapshot =
            handlers
                .sortedWith(compareByDescending<Handler<T>> { it.priority }.thenBy { it.id })
        var delivered = 0
        var firstFailure: Throwable? = null
        val consumedOnce = mutableListOf<Handler<T>>()
        for (handler in snapshot) {
            if (!handler.filter(event)) continue
            try {
                handler.callback(event)
                delivered++
                deliveredCount++
            } catch (failure: Throwable) {
                if (firstFailure == null) firstFailure = failure
            }
            if (handler.once) consumedOnce.add(handler)
        }
        handlers.removeAll(consumedOnce)
        firstFailure?.let { throw it }
        return delivered
    }

    public fun replaySnapshot(): List<T> = replayBuffer.toList()

    public fun clearReplay() {
        replayBuffer.clear()
    }

    public fun clearSubscribers() {
        handlers.clear()
    }
}

/**
 * Deferred dispatch queue over several channels: publish during simulation,
 * dispatch at a fixed point (end of frame) so handler side effects never
 * interleave with system iteration. Order is global FIFO across channels.
 */
public class DeferredEventQueue {
    private val pending: ArrayDeque<() -> Unit> = ArrayDeque()

    public var dispatchedCount: Long = 0L
        private set

    public val pendingCount: Int get() = pending.size
    public val isEmpty: Boolean get() = pending.isEmpty()

    public fun <T : Any> enqueue(
        channel: EventChannel<T>,
        event: T,
    ) {
        pending.addLast { channel.publish(event) }
    }

    public fun enqueueAction(action: () -> Unit) {
        pending.addLast(action)
    }

    /**
     * Dispatches up to [maxEvents] queued events in FIFO order. Events
     * enqueued by handlers during dispatch wait for the next call unless
     * [maxEvents] still has budget — pass a bound to avoid livelock.
     */
    public fun dispatch(maxEvents: Int = Int.MAX_VALUE): Int {
        require(maxEvents >= 0) { "maxEvents must be >= 0" }
        var dispatched = 0
        while (pending.isNotEmpty() && dispatched < maxEvents) {
            val action = pending.removeFirst()
            action()
            dispatched++
            dispatchedCount++
        }
        return dispatched
    }

    public fun clear() {
        pending.clear()
    }
}

/**
 * Registry of named channels, so systems can find each other's channels
 * without hard references. Channel creation is explicit and typed.
 */
public class ChannelRegistry {
    private val channels: MutableMap<String, EventChannel<*>> = mutableMapOf()

    public fun <T : Any> channel(
        name: String,
        replayCapacity: Int = 0,
    ): EventChannel<T> {
        val existing = channels[name]
        if (existing != null) {
            @Suppress("UNCHECKED_CAST")
            return existing as EventChannel<T>
        }
        val created = EventChannel<T>(name, replayCapacity)
        channels[name] = created
        return created
    }

    public fun has(name: String): Boolean = name in channels

    public fun names(): List<String> = channels.keys.sorted()

    public fun remove(name: String): Boolean = channels.remove(name) != null

    public fun totalSubscribers(): Int = channels.values.sumOf { it.subscriberCount }

    public fun totalPublished(): Long = channels.values.sumOf { it.publishedCount }

    public fun clear() {
        channels.clear()
    }
}
