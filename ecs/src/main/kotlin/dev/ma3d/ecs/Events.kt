package dev.ma3d.ecs

import kotlin.reflect.KClass

/**
 * Typed event bus with queued (double-buffered) and immediate dispatch.
 *
 * Queued events are delivered on [EventBus.dispatchQueued] in publication
 * order; events published during dispatch go to the next batch, so handlers
 * cannot cause unbounded recursion. Subscriptions return a token for
 * unsubscribing. Delivery order is subscription order: deterministic.
 */

public class Subscription internal constructor(
    public val id: Long,
    public val eventType: KClass<*>,
)

public class EventBus {
    private data class Handler(
        val id: Long,
        val type: KClass<*>,
        val callback: (Any) -> Unit,
    )

    private val handlers: MutableList<Handler> = mutableListOf()
    private var queue: MutableList<Any> = mutableListOf()
    private var nextId: Long = 0L
    private var dispatching: Boolean = false

    public var publishedCount: Long = 0L
        private set

    public var deliveredCount: Long = 0L
        private set

    public inline fun <reified T : Any> subscribe(noinline handler: (T) -> Unit): Subscription = subscribe(T::class, handler)

    @Suppress("UNCHECKED_CAST")
    public fun <T : Any> subscribe(
        type: KClass<T>,
        handler: (T) -> Unit,
    ): Subscription {
        val id = nextId++
        handlers.add(Handler(id, type) { event -> handler(event as T) })
        return Subscription(id, type)
    }

    public fun unsubscribe(subscription: Subscription): Boolean = handlers.removeAll { it.id == subscription.id }

    public fun subscriberCount(type: KClass<*>): Int = handlers.count { it.type == type }

    public fun clearSubscribers() {
        handlers.clear()
    }

    /** Queues an event for the next [dispatchQueued]. */
    public fun publish(event: Any) {
        queue.add(event)
        publishedCount++
    }

    /** Delivers immediately to current subscribers, in subscription order. */
    public fun publishImmediate(event: Any) {
        publishedCount++
        deliver(event)
    }

    /**
     * Delivers all queued events in publication order. Events published by
     * handlers during this call are queued for the next dispatch.
     * Returns how many events were delivered.
     */
    public fun dispatchQueued(): Int {
        check(!dispatching) { "re-entrant dispatchQueued is not supported" }
        if (queue.isEmpty()) return 0
        val batch = queue
        queue = mutableListOf()
        dispatching = true
        try {
            for (event in batch) deliver(event)
        } finally {
            dispatching = false
        }
        return batch.size
    }

    private fun deliver(event: Any) {
        val type = event::class
        // Snapshot: handlers may subscribe/unsubscribe during delivery.
        for (handler in handlers.toList()) {
            if (handler.type == type) {
                handler.callback(event)
                deliveredCount++
            }
        }
    }

    public fun pendingCount(): Int = queue.size

    public fun clearQueue() {
        queue.clear()
    }
}

/**
 * Double-buffered event channel for one event type: readers see the events
 * written since the last swap; [swap] exchanges buffers (Bevy-style).
 * Events survive one swap, then are dropped, which lets systems read
 * events regardless of intra-frame ordering.
 */
public class EventChannel<T : Any> {
    private var current: MutableList<T> = mutableListOf()
    private var previous: MutableList<T> = mutableListOf()

    public fun send(event: T) {
        current.add(event)
    }

    /** Events from the current and previous buffers, oldest first. */
    public fun read(): List<T> = previous + current

    public fun drain(): List<T> {
        val out = read()
        current.clear()
        previous.clear()
        return out
    }

    public fun swap() {
        val old = previous
        previous = current
        current = old
        current.clear()
    }

    public fun isEmpty(): Boolean = current.isEmpty() && previous.isEmpty()

    public fun size(): Int = current.size + previous.size
}

/** Component lifecycle events emitted by [LifecycleTracker]. */
public sealed interface ComponentEvent {
    public val entity: Entity
    public val componentType: KClass<*>

    public data class Added(
        public override val entity: Entity,
        public override val componentType: KClass<*>,
    ) : ComponentEvent

    public data class Removed(
        public override val entity: Entity,
        public override val componentType: KClass<*>,
    ) : ComponentEvent

    public data class Changed(
        public override val entity: Entity,
        public override val componentType: KClass<*>,
    ) : ComponentEvent
}

/**
 * Tracks component add/remove/change by diffing snapshots of the world for a
 * known set of component types. Call [poll] once per frame; it returns (and
 * optionally publishes) the diff since the last poll, sorted by entity.
 * Change detection uses value equality (data-class components).
 */
public class LifecycleTracker(
    public val knownTypes: List<KClass<*>>,
) {
    private var snapshot: Map<Entity, Map<KClass<*>, Component>> = emptyMap()

    public fun poll(
        world: World,
        bus: EventBus? = null,
    ): List<ComponentEvent> {
        val current = mutableMapOf<Entity, Map<KClass<*>, Component>>()
        for (entity in world.entities()) {
            val components = mutableMapOf<KClass<*>, Component>()
            for (type in knownTypes) {
                @Suppress("UNCHECKED_CAST")
                val component = world.get(entity, type as KClass<Component>)
                if (component != null) components[type] = component
            }
            current[entity] = components
        }
        val events = mutableListOf<ComponentEvent>()
        val allEntities = (snapshot.keys + current.keys).sortedBy { it.index }
        for (entity in allEntities) {
            val before = snapshot[entity] ?: emptyMap()
            val after = current[entity] ?: emptyMap()
            for (type in knownTypes) {
                val oldComponent = before[type]
                val newComponent = after[type]
                when {
                    oldComponent == null && newComponent != null ->
                        events.add(ComponentEvent.Added(entity, type))
                    oldComponent != null && newComponent == null ->
                        events.add(ComponentEvent.Removed(entity, type))
                    oldComponent != null &&
                        newComponent != null &&
                        oldComponent != newComponent ->
                        events.add(ComponentEvent.Changed(entity, type))
                }
            }
        }
        snapshot = current
        if (bus != null) {
            for (event in events) bus.publish(event)
        }
        return events
    }

    public fun reset() {
        snapshot = emptyMap()
    }
}
