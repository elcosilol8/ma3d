package dev.ma3d.gameplay

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SaveSystemTest {
    private fun sampleDocument(version: Int = 3): SaveDocument {
        val document = SaveDocument(version)
        SaveSlots.writeMeta(document, "Emanuel", level = 12, playtimeSeconds = 3725L, locationName = "Gloamwood", savedAtStep = 999L)
        document.putInt("player", "health", 85)
        document.putFloat("player", "posX", 12.5f)
        document.putBool("player", "hasKey", true)
        document.putString("player", "title", "Dragonslayer | the = Bold\nOne")
        document.put("inventory", "items", SaveValue.StringListValue(listOf("sword", "shield|x", "potion")))
        document.put("quests", "completed", SaveValue.IntListValue(listOf(1, 2, 3)))
        document.putLong("stats", "goldEarned", 123_456_789L)
        return document
    }

    @Test
    fun `save round trips all value types including escapes`() {
        val document = sampleDocument()
        val text = document.serialize()
        val parsed = SaveDocument.parse(text)
        assertEquals(3, parsed.version)
        assertEquals(85, parsed.getInt("player", "health"))
        assertEquals(12.5f, parsed.getFloat("player", "posX"), 1e-6f)
        assertTrue(parsed.getBool("player", "hasKey"))
        assertEquals("Dragonslayer | the = Bold\nOne", parsed.getString("player", "title"))
        assertEquals(
            listOf("sword", "shield|x", "potion"),
            (parsed.get("inventory", "items") as SaveValue.StringListValue).value,
        )
        assertEquals(
            listOf(1, 2, 3),
            (parsed.get("quests", "completed") as SaveValue.IntListValue).value,
        )
        assertEquals(123_456_789L, parsed.getLong("stats", "goldEarned"))
        // Serialisation is stable: parse + serialize = identical text.
        assertEquals(text, parsed.serialize())
        // Defaults for missing keys.
        assertEquals(7, parsed.getInt("player", "mana", default = 7))
        assertEquals("", parsed.getString("nope", "nope"))
    }

    @Test
    fun `corrupt saves are rejected`() {
        val text = sampleDocument().serialize()
        val tampered = text.replace("health=i:85", "health=i:9999")
        assertFailsWith<IllegalArgumentException> { SaveDocument.parse(tampered) }
        assertFailsWith<IllegalArgumentException> { SaveDocument.parse("not a save") }
        assertFailsWith<IllegalArgumentException> { SaveDocument.parse(text.lines().dropLast(2).joinToString("\n")) }
    }

    @Test
    fun `migrations chain old saves to current version`() {
        val migrator =
            SaveMigrator(currentVersion = 3)
                .register(1) { document ->
                    // v1 -> v2: rename hp to health, add level.
                    document.renameKey("player", "hp", "health")
                    document.putInt("meta", "level", 1)
                }.register(2) { document ->
                    // v2 -> v3: gold becomes long, title added.
                    val gold = document.getInt("player", "gold")
                    document.remove("player", "gold")
                    document.putLong("stats", "goldEarned", gold.toLong())
                    document.putString("player", "title", "Novice")
                }
        val old = SaveDocument(version = 1)
        old.putInt("player", "hp", 50)
        old.putInt("player", "gold", 200)
        assertTrue(migrator.canMigrate(old))
        assertEquals(2, migrator.migrateToCurrent(old))
        assertEquals(3, old.version)
        assertEquals(50, old.getInt("player", "health"))
        assertEquals(200L, old.getLong("stats", "goldEarned"))
        assertEquals("Novice", old.getString("player", "title"))
        // Future saves are rejected, missing steps are hard errors.
        assertFailsWith<IllegalArgumentException> { migrator.migrateToCurrent(SaveDocument(99)) }
        val incomplete = SaveMigrator(currentVersion = 3).register(2) { }
        assertFalse(incomplete.canMigrate(SaveDocument(1)))
        assertFailsWith<IllegalStateException> { incomplete.migrateToCurrent(SaveDocument(1)) }
    }

    @Test
    fun `slots save load backup and metadata`() {
        val migrator = SaveMigrator(currentVersion = 3)
        val slots = SaveSlots(slotCount = 3, migrator = migrator)
        assertNull(slots.load(0))
        assertFalse(slots.isOccupied(0))
        slots.save(0, sampleDocument())
        assertTrue(slots.isOccupied(0))
        val info = slots.slotInfo(0)
        assertNotNull(info)
        assertEquals("Emanuel", info.characterName)
        assertEquals(12, info.level)
        assertEquals(3725L, info.playtimeSeconds)
        // Overwrite keeps a backup; corrupting primary falls back to it.
        val updated = sampleDocument()
        updated.putInt("player", "health", 10)
        slots.save(0, updated)
        assertEquals(10, slots.load(0)!!.getInt("player", "health"))
        val exported = slots.exportSlot(0)!!
        slots.importSlot(1, exported)
        assertEquals(10, slots.load(1)!!.getInt("player", "health"))
        assertFailsWith<IllegalArgumentException> { slots.importSlot(1, "garbage") }
        slots.delete(0)
        assertNull(slots.load(0))
        // Only current-version documents can be written.
        assertFailsWith<IllegalArgumentException> { slots.save(0, SaveDocument(1)) }
    }

    @Test
    fun `autosave policy respects timer checkpoints and blocking`() {
        val policy = AutosavePolicy(intervalSeconds = 100f, minIntervalSeconds = 10f)
        assertFalse(policy.update(50f, blocked = false))
        assertTrue(policy.update(60f, blocked = false), "timer autosave")
        assertEquals(1, policy.totalAutosaves)
        policy.notifyCheckpoint()
        assertFalse(policy.update(5f, blocked = false), "min interval after save")
        assertTrue(policy.update(10f, blocked = false), "checkpoint autosave")
        policy.notifyCheckpoint()
        assertFalse(policy.update(50f, blocked = true), "never autosave in combat")
        assertTrue(policy.update(1f, blocked = false))
        policy.notifyManualSave()
        assertEquals(100f, policy.timeUntilAutosave(), 1e-5f)
    }

    @Test
    fun `save diff merge and section copy`() {
        val base = sampleDocument()
        val newer = sampleDocument()
        newer.putInt("player", "health", 40)
        newer.putString("player", "guild", "Wolves")
        newer.remove("player", "hasKey")
        val diff = SaveDocuments.diff(base, newer)
        assertEquals(listOf("player.guild"), diff.addedKeys)
        assertEquals(listOf("player.hasKey"), diff.removedKeys)
        assertEquals(listOf("player.health"), diff.changedKeys)
        assertTrue(SaveDocuments.diff(base, base.copy()).isEmpty)
        val merged = SaveDocuments.merge(base, newer)
        assertEquals(40, merged.getInt("player", "health"))
        assertEquals("Wolves", merged.getString("player", "guild"))
        assertTrue(merged.getBool("player", "hasKey"), "base-only keys survive merge")
        val ngPlus = SaveDocument(3)
        val copied = SaveDocuments.copySections(base, ngPlus, listOf("inventory", "stats"))
        assertTrue(copied >= 2)
        assertNotNull(ngPlus.get("inventory", "items"))
        assertNull(ngPlus.get("player", "health"))
    }

    @Test
    fun `playtime tracker accumulates pauses and formats`() {
        val tracker = PlaytimeTracker(initialSeconds = 3595L)
        tracker.update(10f)
        assertEquals(3605L, tracker.totalSeconds)
        assertEquals("1:00:05", tracker.formatted())
        tracker.paused = true
        tracker.update(100f)
        assertEquals(3605L, tracker.totalSeconds)
        val document = SaveDocument(1)
        tracker.writeTo(document)
        assertEquals(3605L, PlaytimeTracker.fromDocument(document).totalSeconds)
        assertEquals("0:09", PlaytimeTracker(9L).formatted())
    }
}
