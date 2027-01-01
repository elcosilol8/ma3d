package dev.ma3d.ecs

/*
 * Typed multi-component query helpers (query3/query4/query2List),
 * split out of Query.kt. Same package and API; results stay ascending
 * by entity index like every other query.
 */

/** Three-component query, ascending by entity index. */
public inline fun <reified A : Component, reified B : Component, reified C : Component> World.query3(
    crossinline visitor: (Entity, A, B, C) -> Unit,
) {
    forEach<A> { entity, a ->
        val b = get<B>(entity) ?: return@forEach
        val c = get<C>(entity) ?: return@forEach
        visitor(entity, a, b, c)
    }
}

/** Four-component query, ascending by entity index. */
public inline fun <
    reified A : Component,
    reified B : Component,
    reified C : Component,
    reified D : Component,
> World.query4(
    crossinline visitor: (Entity, A, B, C, D) -> Unit,
) {
    forEach<A> { entity, a ->
        val b = get<B>(entity) ?: return@forEach
        val c = get<C>(entity) ?: return@forEach
        val d = get<D>(entity) ?: return@forEach
        visitor(entity, a, b, c, d)
    }
}

/** Collects query2 results into a list (snapshot semantics). */
public inline fun <reified A : Component, reified B : Component> World.query2List(): List<Triple<Entity, A, B>> {
    val out = mutableListOf<Triple<Entity, A, B>>()
    query2<A, B> { entity, a, b -> out.add(Triple(entity, a, b)) }
    return out
}
