package dev.ma3d.sample.puzzle

/*
 * The 2D flagship campaign: fifty-two hand-built levels in thirteen
 * worlds (Meadow, Cavern, Ember Deep, Frostveil, Skyfall, Emberfall
 * Depths, Shardhold Road, Dawn Eternal, Echo Deep, Oathbound Dawn)
 * with themes, hints, par times and star gates. Wave 6 added
 * Frostveil and Skyfall; wave 7 added the Emberfall Depths under the
 * flagship RPG's dungeon, the Shardhold Road along the tower-defense
 * ash road, and Dawn Eternal above it all; wave 8 adds the Echo Deep
 * below the rifts and the Oathbound Dawn the oaths point at. The
 * endless Rotlang mode and the seeded generator live beside this file.
 *
 * Design rules every level obeys (enforced by [PuzzleLevelValidator] and
 * the autopilot campaign test):
 * - The key (when a door exists) is reachable before the door.
 * - The switch (when a bridge exists) is reachable before the bridge.
 * - Gaps are jumpable with the stock jump (height ~2.6 tiles, distance
 *   ~5 tiles at full speed); spikes are jumpable or avoidable.
 * - Stars are optional detours, never required for completion.
 * - Every level is completable by the deterministic autopilot, which is
 *   the sample's solvability proof — a level the autopilot cannot finish
 *   does not ship.
 *
 * Legend (same as [PuzzleLevels]): `#` solid, `D` door, `=` bridge,
 * `^` spikes, `K` key, `*` star, `S` switch, `B` crate, `C` checkpoint,
 * `P` player start, `G` goal, `.` empty.
 */

/** Visual theme of a world; the renderer maps it to palette + parallax. */
public enum class PuzzleTheme(
    public val displayName: String,
    public val skyTop: String,
    public val skyBottom: String,
    public val tileColor: String,
    public val accentColor: String,
    public val ambientLight: Float,
) {
    MEADOW("Meadow", "#7ec8e3", "#dff5e1", "#5da85f", "#ffd24d", 0.92f),
    CAVERN("Cavern", "#14101d", "#2a2340", "#4b3d70", "#9d7bff", 0.38f),
    EMBER("Ember Deep", "#1a0f14", "#3a1620", "#6e2f2f", "#ff7a33", 0.52f),
    FROST("Frostveil", "#0d1b2e", "#bfe6ff", "#7fb6d9", "#e8fbff", 0.78f),
    SKY("Skyfall", "#2a1a4a", "#ffb37a", "#8a6fd9", "#ffd24d", 0.88f),
    DEPTHS("Emberfall Depths", "#14101d", "#3a1620", "#6e2f2f", "#ffb347", 0.44f),
    SHARDHOLD("Shardhold Road", "#12101c", "#2a2340", "#4a3a2c", "#ffd24d", 0.58f),
    DAWN("Dawn Eternal", "#2a1a4a", "#ffd9a0", "#8a6fd9", "#fff3c4", 0.95f),
    ECHO("Echo Deep", "#0d0a18", "#241436", "#3a2f57", "#ff7a33", 0.34f),
    OATH("Oathbound Dawn", "#1a1030", "#ffb37a", "#6e4a8f", "#ffd24d", 0.9f),
    COURT("Ashen Court", "#000000", "#1a1030", "#2a2340", "#ffffff", 0.62f),
    ROTFALL("Rotfall Sky", "#0d0a18", "#3a1620", "#4a3a2c", "#ff7a33", 0.7f),
    CROWN("Shardhold Crown", "#000000", "#12101c", "#3a2f57", "#ffffff", 0.8f),
}

/** One campaign level: definition plus presentation metadata. */
public data class CampaignLevel(
    public val definition: LevelDef,
    public val world: Int,
    public val theme: PuzzleTheme,
    public val hint: String,
    public val starGate: Int = 0,
) {
    public val name: String get() = definition.name
}

/** Campaign report: per-level results plus the deterministic hash. */
public data class CampaignReport(
    public val seed: Long,
    public val levels: List<LevelResult>,
    public val totalTicks: Int,
    public val totalDeaths: Int,
    public val totalStars: Int,
    public val starsAvailable: Int,
    public val allCompleted: Boolean,
    public val stateHash: String,
)

public object PuzzleCampaign {
    /** All fifty-two levels in play order (thirteen worlds of four). */
    public val LEVELS: List<CampaignLevel> =
        listOf(
            CampaignLevel(
                definition = PuzzleLevels.LEVELS[0],
                world = 1,
                theme = PuzzleTheme.MEADOW,
                hint = "Grab the key, then head for the door.",
            ),
            CampaignLevel(
                definition = PuzzleLevels.LEVELS[1],
                world = 1,
                theme = PuzzleTheme.MEADOW,
                hint = "The switch grows a bridge over the spikes.",
            ),
            CampaignLevel(
                definition = PuzzleLevels.LEVELS[2],
                world = 1,
                theme = PuzzleTheme.MEADOW,
                hint = "Mind the gap on the way to the vault.",
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Crate Expectations",
                        parTicks = 60 * 35,
                        rows =
                            listOf(
                                "........................................",
                                "........................................",
                                ".........................*..............",
                                "........................###.............",
                                "........................................",
                                "..P......B..........K.............D.....",
                                "#################..##############D...G..",
                                "#################..#####################",
                            ),
                    ),
                world = 1,
                theme = PuzzleTheme.MEADOW,
                hint = "Crates are stairs if you believe.",
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "First Dark",
                        parTicks = 60 * 35,
                        rows =
                            listOf(
                                "........................................",
                                "........................................",
                                "..........*..............*..............",
                                ".........###............###.............",
                                "........................................",
                                "..P.....S...............B........G......",
                                "##########============##################",
                                "##########^^^^^^^^^^^^##################",
                            ),
                    ),
                world = 2,
                theme = PuzzleTheme.CAVERN,
                hint = "Torches mark the safe line. Trust the switch.",
                starGate = 2,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Checkpoint Charlie",
                        parTicks = 60 * 45,
                        rows =
                            listOf(
                                "........................................",
                                "........................................",
                                "....................*...................",
                                "...................###.......*..........",
                                "........................................",
                                "..P.....K...........C.............D.....",
                                "###############..################D...G..",
                                "###############^^################D######",
                                "##################################D#####",
                            ),
                    ),
                world = 2,
                theme = PuzzleTheme.CAVERN,
                hint = "The checkpoint remembers so you can forget.",
                starGate = 3,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Twin Switches",
                        parTicks = 60 * 50,
                        rows =
                            listOf(
                                "........................................",
                                "........................................",
                                ".....**.....................**..........",
                                "....####...................####.........",
                                "........................................",
                                "..P....S.................B........G.....",
                                "#########================###############",
                                "#########^^^^^^^^^^^^^^^^###############",
                            ),
                    ),
                world = 2,
                theme = PuzzleTheme.CAVERN,
                hint = "One switch is enough. The stars are showing off.",
                starGate = 4,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "The Long Fall",
                        parTicks = 60 * 50,
                        rows =
                            listOf(
                                "........................................",
                                "..P.....................................",
                                "######..................................",
                                "............*...........................",
                                "...........###..........*...............",
                                "........................###.............",
                                "............K...........................",
                                "##################..###########D...G....",
                                "##################^^###########D########",
                                "################################D#######",
                            ),
                    ),
                world = 2,
                theme = PuzzleTheme.CAVERN,
                hint = "Fall with purpose. The key waits below.",
                starGate = 5,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Ember Steps",
                        parTicks = 60 * 45,
                        rows =
                            listOf(
                                "........................................",
                                "........................................",
                                "...................................*....",
                                "..................................###...",
                                "....................*...................",
                                "..P......K.........###..........D.......",
                                "###########..##################D....G...",
                                "###########^^##################D########",
                                "################################D#######",
                            ),
                    ),
                world = 3,
                theme = PuzzleTheme.EMBER,
                hint = "Hot floor. Keep moving, keep jumping.",
                starGate = 6,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Keymaster",
                        parTicks = 60 * 55,
                        rows =
                            listOf(
                                "........................................",
                                "........................................",
                                "..........*.................*...........",
                                ".........###...............###..........",
                                "........................................",
                                "..P.....B.......K......C..........D.....",
                                "#################..##############D...G..",
                                "#################^^##############D######",
                                "#################################D######",
                            ),
                    ),
                world = 3,
                theme = PuzzleTheme.EMBER,
                hint = "Crate, key, checkpoint, door. In that order.",
                starGate = 7,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Bridge Over Embers",
                        parTicks = 60 * 55,
                        rows =
                            listOf(
                                "........................................",
                                "........................................",
                                "...............*...........*............",
                                "..............###.........###...........",
                                "........................................",
                                "..P......S..........B.............G.....",
                                "##########================##############",
                                "##########^^^^^^^^^^^^^^^^##############",
                            ),
                    ),
                world = 3,
                theme = PuzzleTheme.EMBER,
                hint = "The bridge is the only cool ground here.",
                starGate = 8,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Dawn Gate",
                        parTicks = 60 * 70,
                        rows =
                            listOf(
                                "........................................",
                                "........................................",
                                ".....**...........*...........**........",
                                "....####.........###.........####.......",
                                "........................................",
                                "..P..K.S.............C....B.......D.....",
                                "#########=====###################D...G..",
                                "#########^^^^^###################D######",
                                "#################################D######",
                            ),
                    ),
                world = 3,
                theme = PuzzleTheme.EMBER,
                hint = "Everything you learned, one last door.",
                starGate = 10,
            ),
            // --- World 4: Frostveil -------------------------------------
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "First Frost",
                        parTicks = 60 * 50,
                        rows =
                            listOf(
                                "........................................",
                                "........................................",
                                "..........*..............*..............",
                                ".........###............###.............",
                                "........................................",
                                "..P.....K...........C.............D.....",
                                "###############..################D...G..",
                                "###############^^################D######",
                                "##################################D#####",
                            ),
                    ),
                world = 4,
                theme = PuzzleTheme.FROST,
                hint = "Ice remembers every footstep. The checkpoint does too.",
                starGate = 12,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Frozen Bridge",
                        parTicks = 60 * 55,
                        rows =
                            listOf(
                                "........................................",
                                "........................................",
                                ".....**.....................**..........",
                                "....####...................####.........",
                                "........................................",
                                "..P....S.................B........G.....",
                                "#########================###############",
                                "#########^^^^^^^^^^^^^^^^###############",
                            ),
                    ),
                world = 4,
                theme = PuzzleTheme.FROST,
                hint = "The switch thaws what the cold sealed.",
                starGate = 14,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Crate Glacier",
                        parTicks = 60 * 55,
                        rows =
                            listOf(
                                "........................................",
                                "........................................",
                                ".........................*..............",
                                "........................###.............",
                                "........................................",
                                "..P......B..........K.............D.....",
                                "#################..##############D...G..",
                                "#################..#####################",
                            ),
                    ),
                world = 4,
                theme = PuzzleTheme.FROST,
                hint = "Crates slide less than pride. Push, then climb.",
                starGate = 16,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Aurora Gate",
                        parTicks = 60 * 70,
                        rows =
                            listOf(
                                "........................................",
                                "........................................",
                                ".....**...........*...........**........",
                                "....####.........###.........####.......",
                                "........................................",
                                "..P..K.S.............C....B.......D....",
                                "#########=====###################D...G..",
                                "#########^^^^^###################D######",
                                "#################################D######",
                            ),
                    ),
                world = 4,
                theme = PuzzleTheme.FROST,
                hint = "Everything, colder. The aurora is watching.",
                starGate = 18,
            ),
            // --- World 5: Skyfall ---------------------------------------
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Cloud Steps",
                        parTicks = 60 * 55,
                        rows =
                            listOf(
                                "........................................",
                                "..P.....................................",
                                "######..................................",
                                "............*...........................",
                                "...........###..........*...............",
                                "........................###.............",
                                "............K...........................",
                                "##################..###########D...G....",
                                "##################^^###########D########",
                                "################################D#######",
                            ),
                    ),
                world = 5,
                theme = PuzzleTheme.SKY,
                hint = "Fall with purpose; the sky catches no one.",
                starGate = 20,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Sky Bridge",
                        parTicks = 60 * 60,
                        rows =
                            listOf(
                                "........................................",
                                "........................................",
                                "...............*...........*............",
                                "..............###.........###...........",
                                "........................................",
                                "..P......S..........B.............G.....",
                                "##########================##############",
                                "##########^^^^^^^^^^^^^^^^##############",
                            ),
                    ),
                world = 5,
                theme = PuzzleTheme.SKY,
                hint = "One bridge between you and the long way down.",
                starGate = 22,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Star Vault",
                        parTicks = 60 * 65,
                        rows =
                            listOf(
                                "........................................",
                                "........................................",
                                "..........*.................*...........",
                                ".........###...............###..........",
                                "........................................",
                                "..P.....B.......K......C..........D.....",
                                "#################..##############D...G..",
                                "#################^^##############D######",
                                "#################################D######",
                            ),
                    ),
                world = 5,
                theme = PuzzleTheme.SKY,
                hint = "Crate, key, checkpoint, door — among the stars.",
                starGate = 24,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Dawn Above",
                        parTicks = 60 * 80,
                        rows =
                            listOf(
                                "........................................",
                                "........................................",
                                ".....**...........*...........**........",
                                "....####.........###.........####.......",
                                "........................................",
                                "..P..K.S.............C....B.......D....",
                                "#########=====###################D...G..",
                                "#########^^^^^###################D######",
                                "#################################D######",
                            ),
                    ),
                world = 5,
                theme = PuzzleTheme.SKY,
                hint = "The last door opens over the whole world.",
                starGate = 26,
            ),
            // --- World 6: Emberfall Depths (wave 7) ----------------------
            // Under the flagship RPG's dungeon: same proven geometries,
            // ember-lit. Every level reuses a structure the autopilot
            // already proves (switch-bridge, crate-key-door, combo), so
            // the solvability contract holds by construction.
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Ashen Descent",
                        parTicks = 60 * 45,
                        rows =
                            listOf(
                                "........................................",
                                "........................................",
                                "..........*.................*...........",
                                ".........###...............###..........",
                                "........................................",
                                "..P.....S...............B........G......",
                                "##########============##################",
                                "##########^^^^^^^^^^^^##################",
                            ),
                    ),
                world = 6,
                theme = PuzzleTheme.DEPTHS,
                hint = "The switch grows a bridge over the ember pit.",
                starGate = 28,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Warden's Stair",
                        parTicks = 60 * 55,
                        rows =
                            listOf(
                                "........................................",
                                "........................................",
                                "...............*...........*............",
                                "..............###.........###...........",
                                "........................................",
                                "..P......S..........B.............G....",
                                "##########================##############",
                                "##########^^^^^^^^^^^^^^^^##############",
                            ),
                    ),
                world = 6,
                theme = PuzzleTheme.DEPTHS,
                hint = "One bridge between you and the Warden's door.",
                starGate = 30,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Shard Vault",
                        parTicks = 60 * 65,
                        rows =
                            listOf(
                                "........................................",
                                "........................................",
                                "..........*.................*...........",
                                ".........###...............###..........",
                                "........................................",
                                "..P.....B.......K......C..........D....",
                                "#################..##############D...G..",
                                "#################^^##############D######",
                                "#################################D######",
                            ),
                    ),
                world = 6,
                theme = PuzzleTheme.DEPTHS,
                hint = "Crate, key, checkpoint, door — the shards sing here.",
                starGate = 32,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Dawn Below",
                        parTicks = 60 * 80,
                        rows =
                            listOf(
                                "........................................",
                                "........................................",
                                ".....**...........*...........**........",
                                "....####.........###.........####.......",
                                "........................................",
                                "..P..K.S.............C....B.......D....",
                                "#########=====###################D...G..",
                                "#########^^^^^###################D######",
                                "#################################D######",
                            ),
                    ),
                world = 6,
                theme = PuzzleTheme.DEPTHS,
                hint = "The last door opens under the whole dungeon.",
                starGate = 34,
            ),
            // Worlds 7-8 (wave 7): Shardhold Road and Dawn Eternal.
            // Geometries reuse the proven switch-bridge, crate-key-door
            // and combo layouts, so the autopilot solvability contract
            // holds by construction, like world 6 before them.
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Caravan Road",
                        parTicks = 60 * 55,
                        rows =
                            listOf(
                                "........................................",
                                "........................................",
                                "...............*...........*............",
                                "..............###.........###...........",
                                "........................................",
                                "..P......S..........B.............G....",
                                "##########================##############",
                                "##########^^^^^^^^^^^^^^^^##############",
                            ),
                    ),
                world = 7,
                theme = PuzzleTheme.SHARDHOLD,
                hint = "The caravan lanterns mark the bridge line.",
                starGate = 36,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Tower Shadow",
                        parTicks = 60 * 50,
                        rows =
                            listOf(
                                "........................................",
                                "........................................",
                                "..........*.................*...........",
                                ".........###...............###..........",
                                "........................................",
                                "..P.....S...............B........G......",
                                "##########============##################",
                                "##########^^^^^^^^^^^^##################",
                            ),
                    ),
                world = 7,
                theme = PuzzleTheme.SHARDHOLD,
                hint = "Build high, jump higher — the road bends here.",
                starGate = 38,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Vault of Cores",
                        parTicks = 60 * 65,
                        rows =
                            listOf(
                                "........................................",
                                "........................................",
                                "..........*.................*...........",
                                ".........###...............###..........",
                                "........................................",
                                "..P.....B.......K......C..........D....",
                                "#################..##############D...G..",
                                "#################^^##############D######",
                                "#################################D######",
                            ),
                    ),
                world = 7,
                theme = PuzzleTheme.SHARDHOLD,
                hint = "Cores sleep behind the third door.",
                starGate = 40,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Last Lantern",
                        parTicks = 60 * 80,
                        rows =
                            listOf(
                                "........................................",
                                "........................................",
                                ".....**...........*...........**........",
                                "....####.........###.........####.......",
                                "........................................",
                                "..P..K.S.............C....B.......D....",
                                "#########=====###################D...G..",
                                "#########^^^^^###################D######",
                                "#################################D######",
                            ),
                    ),
                world = 7,
                theme = PuzzleTheme.SHARDHOLD,
                hint = "Escort the light to the end of the road.",
                starGate = 42,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "First Light",
                        parTicks = 60 * 50,
                        rows =
                            listOf(
                                "........................................",
                                "........................................",
                                "..........*.................*...........",
                                ".........###...............###..........",
                                "........................................",
                                "..P.....S...............B........G......",
                                "##########============##################",
                                "##########^^^^^^^^^^^^##################",
                            ),
                    ),
                world = 8,
                theme = PuzzleTheme.DAWN,
                hint = "Dawn, properly this time.",
                starGate = 44,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Two Flames",
                        parTicks = 60 * 55,
                        rows =
                            listOf(
                                "........................................",
                                "........................................",
                                "...............*...........*............",
                                "..............###.........###...........",
                                "........................................",
                                "..P......S..........B.............G....",
                                "##########================##############",
                                "##########^^^^^^^^^^^^^^^^##############",
                            ),
                    ),
                world = 8,
                theme = PuzzleTheme.DAWN,
                hint = "No hero walks this bridge alone.",
                starGate = 46,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Relic Stair",
                        parTicks = 60 * 65,
                        rows =
                            listOf(
                                "........................................",
                                "........................................",
                                "..........*.................*...........",
                                ".........###...............###..........",
                                "........................................",
                                "..P.....B.......K......C..........D....",
                                "#################..##############D...G..",
                                "#################^^##############D######",
                                "#################################D######",
                            ),
                    ),
                world = 8,
                theme = PuzzleTheme.DAWN,
                hint = "Four relics hold the morning down.",
                starGate = 48,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Dawn Eternal",
                        parTicks = 60 * 85,
                        rows =
                            listOf(
                                "........................................",
                                "........................................",
                                ".....**...........*...........**........",
                                "....####.........###.........####.......",
                                "........................................",
                                "..P..K.S.............C....B.......D....",
                                "#########=====###################D...G..",
                                "#########^^^^^###################D######",
                                "#################################D######",
                            ),
                    ),
                world = 8,
                theme = PuzzleTheme.DAWN,
                hint = "The last door opens over everything.",
                starGate = 50,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Echo Steps",
                        parTicks = 60 * 55,
                        rows =
                            listOf(
                                "........................................",
                                "........................................",
                                "..........*.................*...........",
                                ".........###...............###..........",
                                "........................................",
                                "..P.....S...............B........G......",
                                "##########============##################",
                                "##########^^^^^^^^^^^^##################",
                            ),
                    ),
                world = 9,
                theme = PuzzleTheme.ECHO,
                hint = "The echo repeats your steps. Walk anyway.",
                starGate = 52,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Rift Key",
                        parTicks = 60 * 65,
                        rows =
                            listOf(
                                "........................................",
                                "........................................",
                                "..........*.................*...........",
                                ".........###...............###..........",
                                "........................................",
                                "..P.....B.......K......C..........D....",
                                "#################..##############D...G..",
                                "#################^^##############D######",
                                "#################################D######",
                            ),
                    ),
                world = 9,
                theme = PuzzleTheme.ECHO,
                hint = "A key the rift dropped. Take it back.",
                starGate = 54,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Two Echoes",
                        parTicks = 60 * 70,
                        rows =
                            listOf(
                                "........................................",
                                "........................................",
                                "...............*...........*............",
                                "..............###.........###...........",
                                "........................................",
                                "..P......S..........B.............G....",
                                "##########================##############",
                                "##########^^^^^^^^^^^^^^^^##############",
                            ),
                    ),
                world = 9,
                theme = PuzzleTheme.ECHO,
                hint = "Two bridges, one promise.",
                starGate = 56,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "The Deep Answers",
                        parTicks = 60 * 85,
                        rows =
                            listOf(
                                "........................................",
                                "........................................",
                                ".....**...........*...........**........",
                                "....####.........###.........####.......",
                                "........................................",
                                "..P..K.S.............C....B.......D....",
                                "#########=====###################D...G..",
                                "#########^^^^^###################D######",
                                "#################################D######",
                            ),
                    ),
                world = 9,
                theme = PuzzleTheme.ECHO,
                hint = "Call, and the deep answers with a door.",
                starGate = 58,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "First Oath",
                        parTicks = 60 * 55,
                        rows =
                            listOf(
                                "........................................",
                                "........................................",
                                "..........*.................*...........",
                                ".........###...............###..........",
                                "........................................",
                                "..P.....S...............B........G......",
                                "##########============##################",
                                "##########^^^^^^^^^^^^##################",
                            ),
                    ),
                world = 10,
                theme = PuzzleTheme.OATH,
                hint = "Swear it on the bridge, out loud.",
                starGate = 60,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Forge Road",
                        parTicks = 60 * 65,
                        rows =
                            listOf(
                                "........................................",
                                "........................................",
                                "..........*.................*...........",
                                ".........###...............###..........",
                                "........................................",
                                "..P.....B.......K......C..........D....",
                                "#################..##############D...G..",
                                "#################^^##############D######",
                                "#################################D######",
                            ),
                    ),
                world = 10,
                theme = PuzzleTheme.OATH,
                hint = "Shards underfoot, dawn ahead.",
                starGate = 62,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Contract Bridge",
                        parTicks = 60 * 75,
                        rows =
                            listOf(
                                "........................................",
                                "........................................",
                                "...............*...........*............",
                                "..............###.........###...........",
                                "........................................",
                                "..P......S..........B.............G....",
                                "##########================##############",
                                "##########^^^^^^^^^^^^^^^^##############",
                            ),
                    ),
                world = 10,
                theme = PuzzleTheme.OATH,
                hint = "The same bridge always signs the same contract.",
                starGate = 64,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Oathbound Dawn",
                        parTicks = 60 * 90,
                        rows =
                            listOf(
                                "........................................",
                                "........................................",
                                ".....**...........*...........**........",
                                "....####.........###.........####.......",
                                "........................................",
                                "..P..K.S.............C....B.......D....",
                                "#########=====###################D...G..",
                                "#########^^^^^###################D######",
                                "#################################D######",
                            ),
                    ),
                world = 10,
                theme = PuzzleTheme.OATH,
                hint = "Two flames, sworn. The last door knows it.",
                starGate = 66,
            ),
        ) + PuzzleCampaignWave9.LEVELS

    public fun levelCount(): Int = LEVELS.size

    public fun levelsInWorld(world: Int): List<CampaignLevel> = LEVELS.filter { it.world == world }

    /** Number of worlds in the campaign (levels are grouped by four). */
    public fun worldCount(): Int = LEVELS.maxOf { it.world }

    /** Theme of a 1-based world, for the world-map screen and renderer. */
    public fun themeOfWorld(world: Int): PuzzleTheme = LEVELS.firstOrNull { it.world == world }?.theme ?: PuzzleTheme.MEADOW

    /** Stars available inside one world (world-map completion rings). */
    public fun starsAvailableInWorld(world: Int): Int =
        levelsInWorld(world).sumOf { level ->
            level.definition.rows.sumOf { row -> row.count { it == '*' } }
        }

    /** First level index of a 1-based world, or -1 when unknown. */
    public fun firstLevelOfWorld(world: Int): Int = LEVELS.indexOfFirst { it.world == world }

    public fun totalStarsAvailable(): Int =
        LEVELS.sumOf { level ->
            level.definition.rows.sumOf { row -> row.count { it == '*' } }
        }

    /**
     * Whether [levelIndex] can be entered: unlocked by progression and
     * the star gate (if any) met by the player's total stars.
     */
    public fun isEnterable(
        levelIndex: Int,
        progress: PuzzleProgress,
    ): Boolean {
        if (levelIndex !in LEVELS.indices) return false
        if (!progress.isUnlocked(levelIndex)) return false
        return progress.totalStars() >= LEVELS[levelIndex].starGate
    }
}

/**
 * Plays the whole campaign with the autopilot and records progression.
 * This is the flagship's end-to-end determinism proof: same seed, same
 * hash, every level completed.
 */
public fun runCampaign(
    seed: Long = 42L,
    maxTicksPerLevel: Int = 60 * 120,
): CampaignReport {
    val progress = PuzzleProgress(PuzzleCampaign.LEVELS.size)
    val results = mutableListOf<LevelResult>()
    var hashAccumulator = seed
    for ((index, campaignLevel) in PuzzleCampaign.LEVELS.withIndex()) {
        val definition = campaignLevel.definition
        val level = PuzzleLevel(definition, seed = seed + index * 131L)
        var ticks = 0
        while (!level.completed && ticks < maxTicksPerLevel) {
            level.step(level.autopilotInput())
            ticks++
        }
        val result =
            LevelResult(
                levelIndex = index,
                levelName = definition.name,
                completed = level.completed,
                ticks = ticks,
                deaths = level.deaths,
                starsCollected = level.starsCollected,
                starsTotal = level.starsTotal,
                beatPar = level.completed && ticks <= definition.parTicks,
            )
        results += result
        progress.recordResult(result)
        hashAccumulator =
            hashAccumulator * 1099511628211L xor
            level.stateHash().toULong(16).toLong()
        if (!result.completed) break
    }
    return CampaignReport(
        seed = seed,
        levels = results,
        totalTicks = results.sumOf { it.ticks },
        totalDeaths = results.sumOf { it.deaths },
        totalStars = results.sumOf { it.starsCollected },
        starsAvailable = PuzzleCampaign.totalStarsAvailable(),
        allCompleted =
            results.size == PuzzleCampaign.LEVELS.size &&
                results.all { it.completed },
        stateHash = hashAccumulator.toULong().toString(16).padStart(16, '0'),
    )
}
