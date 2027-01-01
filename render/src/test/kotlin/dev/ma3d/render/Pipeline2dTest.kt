package dev.ma3d.render

import dev.ma3d.math.Vec2
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Pipeline2dTest {
    private fun region(
        texture: Int = 1,
        x: Int = 0,
        y: Int = 0,
        w: Int = 16,
        h: Int = 16,
    ): SpriteRegion = SpriteRegion(TextureId(texture), RectI(x, y, w, h), 256, 256)

    private fun tileset(): Tileset {
        val defs =
            listOf(
                TileDef(TileId(1), "grass", TileCollision.None, group = 1),
                TileDef(TileId(2), "wall", TileCollision.Full, group = 2),
                TileDef(TileId(3), "platform", TileCollision.OneWay(0f), group = 3),
                TileDef(TileId(4), "slope", TileCollision.Slope(SlopeCorner.BOTTOM_LEFT), group = 4),
            ) + (10..60).map { TileDef(TileId(it), "auto$it", TileCollision.None, group = 7) }
        return Tileset("test", TextureId(2), 256, 256, 16, 16, definitions = defs)
    }

    @Test
    fun `batch merges runs and respects painter order`() {
        val builder = SpriteBatchBuilder()
        builder.draw(SpriteDraw(region(1), Vec2(0f, 0f), layer = 1))
        builder.draw(SpriteDraw(region(1), Vec2(20f, 0f), layer = 1))
        builder.draw(SpriteDraw(region(2), Vec2(40f, 0f), layer = 0))
        builder.draw(
            SpriteDraw(region(1), Vec2(60f, 0f), layer = 1, blend = BlendMode.ADDITIVE),
        )
        val batch = builder.build()
        assertEquals(4, batch.submittedSprites)
        assertEquals(16, batch.vertices.size)
        assertEquals(24, batch.indices.size)
        // Layer 0 first, then the two merged layer-1 alpha sprites, then additive.
        assertEquals(3, batch.drawCalls)
        assertEquals(TextureId(2), batch.runs[0].texture)
        assertEquals(2, batch.runs[1].spriteCount)
        assertEquals(BlendMode.ADDITIVE, batch.runs[2].blend)
    }

    @Test
    fun `batch culls off-screen sprites`() {
        val builder = SpriteBatchBuilder(cullRect = RectF(0f, 0f, 100f, 100f))
        builder.draw(SpriteDraw(region(), Vec2(50f, 50f)))
        builder.draw(SpriteDraw(region(), Vec2(500f, 500f)))
        val batch = builder.build()
        assertEquals(1, batch.culledSprites)
        assertEquals(4, batch.vertices.size)
    }

    @Test
    fun `flip swaps uvs and rotation moves corners`() {
        val plain = SpriteBatchBuilder().draw(SpriteDraw(region(), Vec2.ZERO)).build()
        val flipped =
            SpriteBatchBuilder().draw(SpriteDraw(region(), Vec2.ZERO, flipX = true)).build()
        assertTrue(plain.vertices[0].u < plain.vertices[1].u)
        assertTrue(flipped.vertices[0].u > flipped.vertices[1].u)

        val rotated =
            SpriteDraw(region(), Vec2(100f, 100f), rotation = 1.5707964f).bounds()
        assertTrue(abs(rotated.width - 16f) < 0.01f)
        assertTrue(abs(rotated.height - 16f) < 0.01f)
    }

    @Test
    fun `nine slice emits nine quads with fixed corners`() {
        val builder = SpriteBatchBuilder()
        builder.drawNineSlice(
            region(w = 48, h = 48),
            RectF(0f, 0f, 200f, 100f),
            RectI(0, 0, 12, 12),
        )
        val batch = builder.build()
        assertEquals(9, batch.submittedSprites)
        assertEquals(36, batch.vertices.size)
    }

    @Test
    fun `dynamic atlas packs removes and evicts`() {
        val atlas = DynamicAtlas(64, 64, padding = 1)
        val a = atlas.allocate("a", 30, 30)
        val b = atlas.allocate("b", 30, 30)
        assertNotNull(a)
        assertNotNull(b)
        assertTrue(!a.rect.intersects(b.rect))
        assertNull(atlas.allocate("huge", 64, 64))
        assertTrue(atlas.remove("a"))
        assertNotNull(atlas.allocate("c", 30, 30))
        assertTrue(atlas.occupancy() > 0f)

        val tiny = DynamicAtlas(34, 34, padding = 1)
        assertNotNull(tiny.allocate("first", 30, 30))
        atlas.region("b")
        val evicting = tiny.allocate("second", 30, 30, evict = true)
        assertNotNull(evicting)
        assertNull(tiny.region("first"))
    }

    @Test
    fun `clip frame selection honors loop modes`() {
        val frames =
            listOf(
                SpriteFrame(region(x = 0), 0.1f, "step"),
                SpriteFrame(region(x = 16), 0.2f),
                SpriteFrame(region(x = 32), 0.1f, "land"),
            )
        val loop = SpriteClip("walk", frames, AnimationLoopMode.LOOP)
        assertEquals(0, loop.frameIndexAt(0f))
        assertEquals(1, loop.frameIndexAt(0.15f))
        assertEquals(2, loop.frameIndexAt(0.35f))
        assertEquals(0, loop.frameIndexAt(0.45f))
        val once = SpriteClip("jump", frames, AnimationLoopMode.ONCE)
        assertEquals(2, once.frameIndexAt(10f))
        assertTrue(once.isFinished(10f))
        val pingPong = SpriteClip("idle", frames, AnimationLoopMode.PING_PONG)
        assertEquals(1, pingPong.frameIndexAt(0.55f))

        val animator = SpriteAnimator(loop)
        val events = animator.advance(0.36f)
        assertEquals(listOf("land"), events)
    }

    @Test
    fun `tile layer sparse chunks and bounds`() {
        val layer = TileLayer("ground", tileset())
        layer.setTile(-20, -5, TileId(1))
        layer.setTile(100, 50, TileId(2))
        assertEquals(TileId(1), layer.tileAt(-20, -5))
        assertEquals(TileId.EMPTY, layer.tileAt(0, 0))
        assertEquals(2, layer.countNonEmpty())
        val bounds = assertNotNull(layer.bounds())
        assertEquals(-20, bounds.x)
        assertEquals(121, bounds.width)
        layer.setTile(-20, -5, TileId.EMPTY)
        assertEquals(1, layer.countNonEmpty())
        assertEquals(Vec2(1600f, 800f), layer.tileToWorld(TileCoord(100, 50)))
        assertEquals(TileCoord(-1, -1), layer.worldToTile(Vec2(-1f, -1f)))
    }

    @Test
    fun `blob47 has exactly 47 variants`() {
        assertEquals(47, Autotiler.blob47Masks.size)
        assertEquals(0, Autotiler.blob47Variant(0))
        assertEquals(46, Autotiler.blob47Variant(0xFF))
        // Corner without both edges is dropped.
        assertEquals(
            Autotiler.blob47Variant(0b0000_0010),
            Autotiler.blob47Variant(0b0000_0011),
        )
        assertEquals(15, Autotiler.wang16Variant(0xFF))
    }

    @Test
    fun `autotile rewrites group cells by neighborhood`() {
        val layer = TileLayer("auto", tileset())
        layer.fillRect(RectI(0, 0, 3, 3), TileId(10))
        val changed = Autotiler.applyBlob47(layer, RectI(0, 0, 3, 3), group = 7, TileId(10))
        assertEquals(9, changed)
        // Center has all neighbors: last variant.
        assertEquals(TileId(10 + 46), layer.tileAt(1, 1))
        // Corner has fewer neighbors than center.
        assertTrue(layer.tileAt(0, 0).value < layer.tileAt(1, 1).value)
    }

    @Test
    fun `move and collide stops at walls and lands on one-way`() {
        val layer = TileLayer("solid", tileset())
        layer.fillRect(RectI(0, 5, 10, 1), TileId(2))
        layer.setTile(5, 2, TileId(2))
        val falling = RectF(32f, 0f, 12f, 12f)
        val landed = TileCollisionQueries.moveAndCollide(layer, falling, Vec2(0f, 200f))
        assertTrue(landed.hitBottom)
        assertEquals(5 * 16f - 12f, landed.box.y)

        val running = RectF(0f, 2 * 16f, 12f, 12f)
        val blocked = TileCollisionQueries.moveAndCollide(layer, running, Vec2(200f, 0f))
        assertTrue(blocked.hitRight)
        assertEquals(5 * 16f - 12f, blocked.box.x)

        val oneWay = TileLayer("oneway", tileset())
        oneWay.fillRect(RectI(0, 4, 6, 1), TileId(3))
        val fromAbove =
            TileCollisionQueries.moveAndCollide(
                oneWay,
                RectF(16f, 40f, 12f, 12f),
                Vec2(0f, 30f),
            )
        assertTrue(fromAbove.hitBottom)
        assertEquals(4 * 16f - 12f, fromAbove.box.y)
        val fromBelow =
            TileCollisionQueries.moveAndCollide(
                oneWay,
                RectF(16f, 90f, 12f, 12f),
                Vec2(0f, -40f),
            )
        assertTrue(!fromBelow.hitTop)
    }

    @Test
    fun `raycast hits wall with normal and flood fill replaces region`() {
        val layer = TileLayer("solid", tileset())
        layer.fillRect(RectI(4, 0, 1, 6), TileId(2))
        val hit =
            TileCollisionQueries.raycast(layer, Vec2(8f, 40f), Vec2(1f, 0f), 500f)
        assertNotNull(hit)
        assertEquals(TileCoord(4, 2), hit.coord)
        assertEquals(Vec2(-1f, 0f), hit.normal)
        assertNull(
            TileCollisionQueries.raycast(layer, Vec2(8f, 40f), Vec2(-1f, 0f), 500f),
        )

        val regionLayer = TileLayer("paint", tileset())
        regionLayer.fillRect(RectI(0, 0, 4, 4), TileId(1))
        regionLayer.setTile(1, 1, TileId(2))
        val replaced = TileCollisionQueries.floodFill(regionLayer, TileCoord(0, 0), TileId(3))
        assertEquals(15, replaced)
        assertEquals(TileId(2), regionLayer.tileAt(1, 1))
    }

    @Test
    fun `slope solidity and surface height`() {
        val layer = TileLayer("slopes", tileset())
        layer.setTile(0, 0, TileId(4))
        assertTrue(TileCollisionQueries.isSolidAt(layer, Vec2(2f, 14f)))
        assertTrue(!TileCollisionQueries.isSolidAt(layer, Vec2(14f, 2f)))
        val surface = TileCollisionQueries.slopeSurfaceY(layer, TileCoord(0, 0), 8f)
        assertNotNull(surface)
        assertTrue(abs(surface - 8f) < 0.001f)
    }

    @Test
    fun `camera transforms round trip and zoom keeps anchor`() {
        val camera = Camera2d(Vec2(100f, 50f), Vec2(800f, 600f), zoom = 2f)
        val world = Vec2(140f, 90f)
        val screen = camera.worldToScreen(world)
        val back = camera.screenToWorld(screen)
        assertTrue(abs(back.x - world.x) < 0.001f)
        assertTrue(abs(back.y - world.y) < 0.001f)
        assertEquals(Vec2(400f, 300f), camera.worldToScreen(camera.position))

        val anchorWorld = camera.screenToWorld(Vec2(600f, 450f))
        camera.zoomAt(Vec2(600f, 450f), 4f)
        val after = camera.screenToWorld(Vec2(600f, 450f))
        assertTrue(abs(after.x - anchorWorld.x) < 0.01f)
        assertTrue(abs(after.y - anchorWorld.y) < 0.01f)
    }

    @Test
    fun `camera follow deadzone bounds and shake decay`() {
        val camera = Camera2d(Vec2.ZERO, Vec2(320f, 240f), zoom = 1f)
        camera.bounds = RectF(0f, 0f, 640f, 480f)
        camera.clampToBounds()
        assertEquals(Vec2(160f, 120f), camera.position)

        val follow = FollowSettings(deadzone = Vec2(40f, 40f), smoothing = 0f)
        camera.update(0.016f, target = Vec2(170f, 130f), follow = follow)
        assertEquals(Vec2(160f, 120f), camera.position)
        camera.update(0.016f, target = Vec2(400f, 120f), follow = follow)
        assertTrue(camera.position.x > 160f)

        camera.addTrauma(0.8f)
        assertTrue(camera.shakeOffset().length() > 0f)
        repeat(120) { camera.update(1f / 60f) }
        assertEquals(0f, camera.trauma)
        assertEquals(Vec2.ZERO, camera.shakeOffset())
    }

    @Test
    fun `parallax repeat origins cover view`() {
        val layer = ParallaxLayer("bg", Vec2(0.5f, 0.5f), repeatX = true, repeatY = true)
        val origins =
            layer.repeatOrigins(
                RectF(0f, 0f, 320f, 240f),
                Vec2(100f, 60f),
                Vec2(128f, 128f),
            )
        assertTrue(origins.size >= 6)
        val framing =
            CameraFraming.zoomToFit(
                listOf(Vec2(0f, 0f), Vec2(200f, 100f)),
                Vec2(800f, 600f),
                margin = 50f,
                minZoom = 0.5f,
                maxZoom = 4f,
            )
        assertEquals(Vec2(100f, 50f), framing.first)
        assertTrue(framing.second in 0.5f..4f)
    }
}
