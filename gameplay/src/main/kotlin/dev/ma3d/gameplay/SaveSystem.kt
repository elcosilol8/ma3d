package dev.ma3d.gameplay

/*
 * Versioned save system: typed sections, stable text serialisation with
 * checksum, step-by-step migrations and slots with backup-on-overwrite.
 * A save written by any older version loads through the migration chain;
 * corruption is detected, never silently half-loaded.
 */

/** Typed value stored in a save section. */
public sealed interface SaveValue {
    public data class IntValue(
        public val value: Int,
    ) : SaveValue

    public data class LongValue(
        public val value: Long,
    ) : SaveValue

    public data class FloatValue(
        public val value: Float,
    ) : SaveValue

    public data class BoolValue(
        public val value: Boolean,
    ) : SaveValue

    public data class StringValue(
        public val value: String,
    ) : SaveValue

    public data class IntListValue(
        public val value: List<Int>,
    ) : SaveValue

    public data class StringListValue(
        public val value: List<String>,
    ) : SaveValue
}

/**
 * A versioned save document: named sections of typed key/value pairs.
 * Serialises to a stable text format (sorted keys) with an FNV checksum, so
 * saves diff cleanly, corruption is detected, and migrations transform old
 * documents step by step to the current version.
 */
public class SaveDocument(
    public var version: Int,
    sections: Map<String, Map<String, SaveValue>> = emptyMap(),
) {
    init {
        require(version >= 1) { "save version must be >= 1" }
    }

    private val sections: MutableMap<String, MutableMap<String, SaveValue>> =
        sections.mapValues { it.value.toMutableMap() }.toMutableMap()

    public fun sectionNames(): List<String> = sections.keys.sorted()

    public fun keys(section: String): List<String> = sections[section]?.keys?.sorted() ?: emptyList()

    public fun put(
        section: String,
        key: String,
        value: SaveValue,
    ) {
        require(section.isNotBlank() && key.isNotBlank()) { "section/key must not be blank" }
        require(!section.contains('.') && !key.contains('=') && !key.contains('\n')) {
            "section/key contain illegal characters"
        }
        sections.getOrPut(section) { mutableMapOf() }[key] = value
    }

    public fun putInt(
        section: String,
        key: String,
        value: Int,
    ) {
        put(section, key, SaveValue.IntValue(value))
    }

    public fun putLong(
        section: String,
        key: String,
        value: Long,
    ) {
        put(section, key, SaveValue.LongValue(value))
    }

    public fun putFloat(
        section: String,
        key: String,
        value: Float,
    ) {
        put(section, key, SaveValue.FloatValue(value))
    }

    public fun putBool(
        section: String,
        key: String,
        value: Boolean,
    ) {
        put(section, key, SaveValue.BoolValue(value))
    }

    public fun putString(
        section: String,
        key: String,
        value: String,
    ) {
        put(section, key, SaveValue.StringValue(value))
    }

    public fun get(
        section: String,
        key: String,
    ): SaveValue? = sections[section]?.get(key)

    public fun getInt(
        section: String,
        key: String,
        default: Int = 0,
    ): Int = (get(section, key) as? SaveValue.IntValue)?.value ?: default

    public fun getLong(
        section: String,
        key: String,
        default: Long = 0L,
    ): Long =
        when (val value = get(section, key)) {
            is SaveValue.LongValue -> value.value
            is SaveValue.IntValue -> value.value.toLong()
            else -> default
        }

    public fun getFloat(
        section: String,
        key: String,
        default: Float = 0f,
    ): Float =
        when (val value = get(section, key)) {
            is SaveValue.FloatValue -> value.value
            is SaveValue.IntValue -> value.value.toFloat()
            else -> default
        }

    public fun getBool(
        section: String,
        key: String,
        default: Boolean = false,
    ): Boolean = (get(section, key) as? SaveValue.BoolValue)?.value ?: default

    public fun getString(
        section: String,
        key: String,
        default: String = "",
    ): String = (get(section, key) as? SaveValue.StringValue)?.value ?: default

    public fun remove(
        section: String,
        key: String,
    ): Boolean = sections[section]?.remove(key) != null

    public fun renameKey(
        section: String,
        oldKey: String,
        newKey: String,
    ): Boolean {
        val sectionMap = sections[section] ?: return false
        val value = sectionMap.remove(oldKey) ?: return false
        sectionMap[newKey] = value
        return true
    }

    public fun copy(): SaveDocument = SaveDocument(version, sections)

    /** Stable serialisation: header, sorted entries, checksum line. */
    public fun serialize(): String {
        val builder = StringBuilder()
        builder.append("MA3D_SAVE version=").append(version).append('\n')
        for (section in sectionNames()) {
            for (key in keys(section)) {
                val value = sections.getValue(section).getValue(key)
                builder
                    .append(section)
                    .append('.')
                    .append(key)
                    .append('=')
                builder.append(encodeValue(value)).append('\n')
            }
        }
        val payload = builder.toString()
        return payload + "checksum=" + checksum(payload).toString(16) + "\n"
    }

    public companion object {
        public fun checksum(payload: String): Long {
            var hash = -3750763034362895579L
            for (char in payload) {
                hash = hash xor char.code.toLong()
                hash *= 1099511628211L
            }
            return hash
        }

        /** Parses and validates a serialised save; throws on corruption. */
        public fun parse(text: String): SaveDocument {
            val lines = text.trim().lines()
            require(lines.size >= 2) { "save file too short" }
            val header = lines.first()
            require(header.startsWith("MA3D_SAVE version=")) { "not a Ma3d save file" }
            val version =
                header.removePrefix("MA3D_SAVE version=").trim().toIntOrNull()
                    ?: throw IllegalArgumentException("bad save version in header")
            val checksumLine = lines.last()
            require(checksumLine.startsWith("checksum=")) { "save file missing checksum" }
            val storedChecksum =
                checksumLine.removePrefix("checksum=").trim().toLongOrNull(16)
                    ?: throw IllegalArgumentException("bad save checksum")
            val payload = lines.dropLast(1).joinToString("\n") + "\n"
            require(checksum(payload) == storedChecksum) { "save checksum mismatch (corrupt or tampered)" }
            val document = SaveDocument(version)
            for (line in lines.subList(1, lines.size - 1)) {
                if (line.isBlank()) continue
                val equals = line.indexOf('=')
                require(equals > 0) { "malformed save line: $line" }
                val path = line.substring(0, equals)
                val dot = path.indexOf('.')
                require(dot > 0) { "malformed save key: $path" }
                val section = path.substring(0, dot)
                val key = path.substring(dot + 1)
                document.put(section, key, decodeValue(line.substring(equals + 1)))
            }
            return document
        }

        private fun encodeValue(value: SaveValue): String =
            when (value) {
                is SaveValue.IntValue -> "i:${value.value}"
                is SaveValue.LongValue -> "l:${value.value}"
                is SaveValue.FloatValue -> "f:${value.value}"
                is SaveValue.BoolValue -> "b:${value.value}"
                is SaveValue.StringValue -> "s:${escape(value.value)}"
                is SaveValue.IntListValue -> "il:${value.value.joinToString(",")}"
                is SaveValue.StringListValue -> "sl:${value.value.joinToString("|") { escape(it) }}"
            }

        private fun decodeValue(text: String): SaveValue {
            val colon = text.indexOf(':')
            require(colon > 0) { "malformed save value: $text" }
            val tag = text.substring(0, colon)
            val raw = text.substring(colon + 1)
            return when (tag) {
                "i" -> SaveValue.IntValue(raw.toInt())
                "l" -> SaveValue.LongValue(raw.toLong())
                "f" -> SaveValue.FloatValue(raw.toFloat())
                "b" -> SaveValue.BoolValue(raw.toBooleanStrict())
                "s" -> SaveValue.StringValue(unescape(raw))
                "il" ->
                    SaveValue.IntListValue(
                        if (raw.isEmpty()) emptyList() else raw.split(",").map { it.toInt() },
                    )
                "sl" ->
                    SaveValue.StringListValue(
                        if (raw.isEmpty()) emptyList() else splitEscaped(raw).map { unescape(it) },
                    )
                else -> throw IllegalArgumentException("unknown save value tag: $tag")
            }
        }

        /** Splits on unescaped '|' only, keeping escape sequences intact. */
        private fun splitEscaped(text: String): List<String> {
            val parts = mutableListOf<String>()
            val current = StringBuilder()
            var index = 0
            while (index < text.length) {
                val char = text[index]
                if (char == '\\' && index + 1 < text.length) {
                    current.append(char).append(text[index + 1])
                    index += 2
                } else if (char == '|') {
                    parts += current.toString()
                    current.clear()
                    index++
                } else {
                    current.append(char)
                    index++
                }
            }
            parts += current.toString()
            return parts
        }

        private fun escape(text: String): String =
            text
                .replace("\\", "\\\\")
                .replace("\n", "\\n")
                .replace("|", "\\|")
                .replace("=", "\\=")

        private fun unescape(text: String): String {
            val builder = StringBuilder()
            var index = 0
            while (index < text.length) {
                val char = text[index]
                if (char == '\\' && index + 1 < text.length) {
                    when (text[index + 1]) {
                        'n' -> builder.append('\n')
                        '\\' -> builder.append('\\')
                        '|' -> builder.append('|')
                        '=' -> builder.append('=')
                        else -> builder.append(text[index + 1])
                    }
                    index += 2
                } else {
                    builder.append(char)
                    index++
                }
            }
            return builder.toString()
        }
    }
}

/** One migration step: transforms a document from version N to N+1. */
public fun interface SaveMigration {
    public fun migrate(document: SaveDocument)
}

/**
 * Registry of migrations; [migrateToCurrent] applies them in order, so a
 * v1 save from launch day still loads after ten schema changes. Missing a
 * step is a hard error, never a silent partial load.
 */
public class SaveMigrator(
    public val currentVersion: Int,
) {
    init {
        require(currentVersion >= 1) { "currentVersion must be >= 1" }
    }

    private val migrations = HashMap<Int, SaveMigration>()

    /** Registers the step from [fromVersion] to fromVersion+1. */
    public fun register(
        fromVersion: Int,
        migration: SaveMigration,
    ): SaveMigrator {
        require(fromVersion in 1 until currentVersion) { "migration version out of range" }
        migrations[fromVersion] = migration
        return this
    }

    public fun canMigrate(document: SaveDocument): Boolean {
        if (document.version > currentVersion) return false
        var version = document.version
        while (version < currentVersion) {
            if (version !in migrations) return false
            version++
        }
        return true
    }

    /** Migrates in place to [currentVersion]; returns steps applied. */
    public fun migrateToCurrent(document: SaveDocument): Int {
        require(document.version <= currentVersion) {
            "save version ${document.version} is newer than supported $currentVersion"
        }
        var steps = 0
        while (document.version < currentVersion) {
            val migration =
                migrations[document.version]
                    ?: throw IllegalStateException("missing save migration from version ${document.version}")
            migration.migrate(document)
            document.version++
            steps++
        }
        return steps
    }
}

/** Metadata shown in a save-slot picker without loading the whole save. */
public data class SaveSlotInfo(
    public val slot: Int,
    public val version: Int,
    public val characterName: String,
    public val level: Int,
    public val playtimeSeconds: Long,
    public val locationName: String,
    public val savedAtStep: Long,
)

/**
 * In-memory save slots with backup-on-overwrite: saving over a slot keeps
 * the previous document as a backup, and loading a corrupt slot falls back
 * to the backup instead of losing the character.
 */
public class SaveSlots(
    public val slotCount: Int = 3,
    public val migrator: SaveMigrator,
) {
    init {
        require(slotCount >= 1) { "slotCount must be >= 1" }
    }

    private val slots = arrayOfNulls<String>(slotCount)
    private val backups = arrayOfNulls<String>(slotCount)

    public fun save(
        slot: Int,
        document: SaveDocument,
    ) {
        require(slot in 0 until slotCount) { "slot out of range" }
        require(document.version == migrator.currentVersion) {
            "only current-version saves can be written (got ${document.version})"
        }
        backups[slot] = slots[slot]
        slots[slot] = document.serialize()
    }

    /** Loads and migrates a slot; falls back to backup on corruption. */
    public fun load(slot: Int): SaveDocument? {
        require(slot in 0 until slotCount) { "slot out of range" }
        val primary = slots[slot] ?: return null
        return try {
            val document = SaveDocument.parse(primary)
            migrator.migrateToCurrent(document)
            document
        } catch (corrupt: IllegalArgumentException) {
            val backup = backups[slot] ?: throw corrupt
            val document = SaveDocument.parse(backup)
            migrator.migrateToCurrent(document)
            document
        }
    }

    /** Raw slot text for file persistence by the platform layer. */
    public fun exportSlot(slot: Int): String? {
        require(slot in 0 until slotCount) { "slot out of range" }
        return slots[slot]
    }

    public fun importSlot(
        slot: Int,
        text: String,
    ) {
        require(slot in 0 until slotCount) { "slot out of range" }
        // Validate before accepting: parse throws on corruption.
        SaveDocument.parse(text)
        backups[slot] = slots[slot]
        slots[slot] = text
    }

    public fun delete(slot: Int) {
        require(slot in 0 until slotCount) { "slot out of range" }
        slots[slot] = null
        backups[slot] = null
    }

    public fun isOccupied(slot: Int): Boolean {
        require(slot in 0 until slotCount) { "slot out of range" }
        return slots[slot] != null
    }

    /** Slot picker metadata from the conventional "meta" section. */
    public fun slotInfo(slot: Int): SaveSlotInfo? {
        val document = load(slot) ?: return null
        return SaveSlotInfo(
            slot = slot,
            version = document.version,
            characterName = document.getString("meta", "characterName", "Unknown"),
            level = document.getInt("meta", "level", 1),
            playtimeSeconds = document.getLong("meta", "playtimeSeconds", 0L),
            locationName = document.getString("meta", "locationName", ""),
            savedAtStep = document.getLong("meta", "savedAtStep", 0L),
        )
    }

    public companion object {
        /** Writes the conventional meta section the slot picker reads. */
        public fun writeMeta(
            document: SaveDocument,
            characterName: String,
            level: Int,
            playtimeSeconds: Long,
            locationName: String,
            savedAtStep: Long,
        ) {
            document.putString("meta", "characterName", characterName)
            document.putInt("meta", "level", level)
            document.putLong("meta", "playtimeSeconds", playtimeSeconds)
            document.putString("meta", "locationName", locationName)
            document.putLong("meta", "savedAtStep", savedAtStep)
        }
    }
}

/**
 * Autosave policy: save on a timer, on checkpoints, and when progress is at
 * risk (low health entering a new area), but never during combat/cutscenes
 * and never more often than the minimum interval (disk wear, stutter).
 */
public class AutosavePolicy(
    public val intervalSeconds: Float = 300f,
    public val minIntervalSeconds: Float = 30f,
) {
    init {
        require(intervalSeconds > 0f && minIntervalSeconds >= 0f) { "autosave intervals invalid" }
        require(minIntervalSeconds <= intervalSeconds) { "min interval must be <= interval" }
    }

    private var timeSinceSave: Float = 0f
    private var checkpointPending: Boolean = false

    public var totalAutosaves: Int = 0
        private set

    public fun notifyCheckpoint() {
        checkpointPending = true
    }

    /**
     * Advances time; returns true when an autosave should happen now.
     * [blocked] covers combat/cutscene/loading states.
     */
    public fun update(
        dt: Float,
        blocked: Boolean,
    ): Boolean {
        require(dt > 0f) { "dt must be > 0" }
        timeSinceSave += dt
        if (blocked) return false
        val due =
            checkpointPending &&
                timeSinceSave >= minIntervalSeconds ||
                timeSinceSave >= intervalSeconds
        if (!due) return false
        timeSinceSave = 0f
        checkpointPending = false
        totalAutosaves++
        return true
    }

    /** Manual save resets the autosave clock too. */
    public fun notifyManualSave() {
        timeSinceSave = 0f
        checkpointPending = false
    }

    public fun timeUntilAutosave(): Float = maxOf(0f, intervalSeconds - timeSinceSave)
}

/** Difference between two save documents (cloud-sync conflict UI). */
public data class SaveDiff(
    public val addedKeys: List<String>,
    public val removedKeys: List<String>,
    public val changedKeys: List<String>,
) {
    public val isEmpty: Boolean get() = addedKeys.isEmpty() && removedKeys.isEmpty() && changedKeys.isEmpty()
    public val totalChanges: Int get() = addedKeys.size + removedKeys.size + changedKeys.size
}

/** Save document comparison and merge helpers. */
public object SaveDocuments {
    private fun flatKeys(document: SaveDocument): Map<String, SaveValue> {
        val result = LinkedHashMap<String, SaveValue>()
        for (section in document.sectionNames()) {
            for (key in document.keys(section)) {
                result["$section.$key"] = document.get(section, key)!!
            }
        }
        return result
    }

    public fun diff(
        older: SaveDocument,
        newer: SaveDocument,
    ): SaveDiff {
        val oldKeys = flatKeys(older)
        val newKeys = flatKeys(newer)
        return SaveDiff(
            addedKeys = (newKeys.keys - oldKeys.keys).sorted(),
            removedKeys = (oldKeys.keys - newKeys.keys).sorted(),
            changedKeys =
                oldKeys.keys
                    .intersect(newKeys.keys)
                    .filter { oldKeys[it] != newKeys[it] }
                    .sorted(),
        )
    }

    /**
     * Merges [overlay] onto [base] (settings sync, NG+ carry-over): overlay
     * keys win, base-only keys survive. Versions must match.
     */
    public fun merge(
        base: SaveDocument,
        overlay: SaveDocument,
    ): SaveDocument {
        require(base.version == overlay.version) { "cannot merge different save versions" }
        val merged = base.copy()
        for (section in overlay.sectionNames()) {
            for (key in overlay.keys(section)) {
                merged.put(section, key, overlay.get(section, key)!!)
            }
        }
        return merged
    }

    /** Copies selected sections from one document to another (NG+). */
    public fun copySections(
        from: SaveDocument,
        to: SaveDocument,
        sections: List<String>,
    ): Int {
        var copied = 0
        for (section in sections) {
            for (key in from.keys(section)) {
                to.put(section, key, from.get(section, key)!!)
                copied++
            }
        }
        return copied
    }
}

/**
 * Tracks playtime across sessions, stored in the save's meta section.
 * Pauses when the game is paused; formats for the slot picker.
 */
public class PlaytimeTracker(
    initialSeconds: Long = 0L,
) {
    init {
        require(initialSeconds >= 0L) { "initialSeconds must be >= 0" }
    }

    public var totalSeconds: Long = initialSeconds
        private set
    private var fractional: Float = 0f
    public var paused: Boolean = false

    public fun update(dt: Float) {
        require(dt >= 0f) { "dt must be >= 0" }
        if (paused) return
        fractional += dt
        while (fractional >= 1f) {
            fractional -= 1f
            totalSeconds++
        }
    }

    public fun formatted(): String {
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            "%d:%02d:%02d".format(hours, minutes, seconds)
        } else {
            "%d:%02d".format(minutes, seconds)
        }
    }

    public fun writeTo(document: SaveDocument) {
        document.putLong("meta", "playtimeSeconds", totalSeconds)
    }

    public companion object {
        public fun fromDocument(document: SaveDocument): PlaytimeTracker = PlaytimeTracker(document.getLong("meta", "playtimeSeconds", 0L))
    }
}
