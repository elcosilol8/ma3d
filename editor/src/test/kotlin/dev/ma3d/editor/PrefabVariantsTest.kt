package dev.ma3d.editor

import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

public class PrefabVariantsTest {
    private fun enemyPrefab(): PrefabAsset =
        PrefabAsset(
            id = "enemy_basic",
            name = "Enemy",
            root =
                PrefabNodeData(
                    id = "root",
                    name = "Enemy",
                    components =
                        listOf(
                            ComponentData(
                                "Health",
                                mapOf(
                                    "hp" to PropertyValue.IntValue(100),
                                    "regen" to PropertyValue.FloatValue(0.5),
                                ),
                            ),
                            ComponentData(
                                "Sprite",
                                mapOf("texture" to PropertyValue.AssetRefValue("assets/enemy.png")),
                            ),
                        ),
                    children =
                        listOf(
                            PrefabNodeData(
                                id = "weapon",
                                name = "Weapon",
                                transform = Transform(position = Vec3(0.5f, 1f, 0f)),
                                components =
                                    listOf(
                                        ComponentData("Damage", mapOf("amount" to PropertyValue.IntValue(10))),
                                    ),
                            ),
                        ),
                ),
        )

    @Test
    public fun variantAndInstanceOverridesResolveInOrder() {
        val boss =
            PrefabAsset(
                id = "enemy_boss",
                name = "Boss",
                root = enemyPrefab().root,
                baseId = "enemy_basic",
                overrides =
                    listOf(
                        PropertyOverride(
                            listOf("root"),
                            "Health",
                            "hp",
                            PropertyValue.IntValue(500),
                        ),
                    ),
            )
        val registry = PrefabRegistry(listOf(enemyPrefab(), boss))
        assertEquals(listOf("enemy_basic", "enemy_boss"), registry.variantChain("enemy_boss").map { it.id })
        val resolved = registry.resolve("enemy_boss")
        assertEquals(
            PropertyValue.IntValue(500),
            resolved.component("Health")!!.properties["hp"],
        )
        // Instance override wins over variant.
        val instance =
            registry.resolve(
                "enemy_boss",
                instanceOverrides =
                    listOf(PropertyOverride(listOf("root"), "Health", "hp", PropertyValue.IntValue(750))),
            )
        assertEquals(PropertyValue.IntValue(750), instance.component("Health")!!.properties["hp"])
        // Nested node override by path.
        val weaponDamage =
            registry.resolve(
                "enemy_basic",
                instanceOverrides =
                    listOf(
                        PropertyOverride(
                            listOf("root", "weapon"),
                            "Damage",
                            "amount",
                            PropertyValue.IntValue(25),
                        ),
                    ),
            )
        assertEquals(
            PropertyValue.IntValue(25),
            weaponDamage.findByPath(listOf("root", "weapon"))!!.component("Damage")!!.properties["amount"],
        )
        assertTrue(registry.validate().isEmpty(), registry.validate().toString())
    }

    @Test
    public fun extractAndApplyOverrides() {
        val registry = PrefabRegistry(listOf(enemyPrefab()))
        val base = registry.resolve("enemy_basic")
        val edited =
            registry.resolve(
                "enemy_basic",
                instanceOverrides =
                    listOf(PropertyOverride(listOf("root"), "Health", "hp", PropertyValue.IntValue(42))),
            )
        val extracted = registry.extractOverrides(base, edited)
        assertEquals(1, extracted.size)
        assertEquals("root:Health.hp", extracted[0].address())
        val baked = registry.applyOverridesToPrefab("enemy_basic", extracted)
        assertEquals(
            PropertyValue.IntValue(42),
            baked.root.component("Health")!!.properties["hp"],
        )
    }

    @Test
    public fun prefabCodecRoundTrip() {
        val asset = enemyPrefab()
        val text = PrefabCodec.encode(asset)
        val decoded = PrefabCodec.decode(text)
        assertEquals(asset, decoded)
        assertEquals(text, PrefabCodec.encode(decoded))
        val variant =
            PrefabAsset(
                id = "enemy_fast",
                name = "Fast Enemy",
                root = asset.root,
                baseId = "enemy_basic",
                overrides =
                    listOf(PropertyOverride(listOf("root"), "Health", "hp", PropertyValue.IntValue(60))),
            )
        val variantText = PrefabCodec.encode(variant)
        assertEquals(variant, PrefabCodec.decode(variantText))
    }

    @Test
    public fun nestedPrefabInstantiationAndCycleDetection() {
        val squad =
            PrefabAsset(
                id = "squad",
                name = "Squad",
                root =
                    PrefabNodeData(
                        id = "root",
                        name = "Squad",
                        children =
                            listOf(
                                PrefabNodeData(
                                    id = "member1",
                                    name = "Member1",
                                    transform = Transform(position = Vec3(2f, 0f, 0f)),
                                    nestedPrefabId = "enemy_basic",
                                ),
                            ),
                    ),
            )
        val registry = PrefabRegistry(listOf(enemyPrefab(), squad))
        val instance = registry.instantiate("squad")
        val member = instance.findByName("Member1")!!
        assertEquals(2f, member.localTransform.position.x)
        assertTrue(instance.findByName("Weapon") != null)

        val cyclic =
            PrefabRegistry(
                listOf(
                    PrefabAsset(
                        id = "a",
                        name = "A",
                        root = PrefabNodeData("root", "A", nestedPrefabId = "b"),
                    ),
                    PrefabAsset(
                        id = "b",
                        name = "B",
                        root = PrefabNodeData("root", "B", nestedPrefabId = "a"),
                    ),
                ),
            )
        assertFailsWith<IllegalArgumentException> { cyclic.instantiate("a") }
    }

    @Test
    public fun sceneDslBuilderEmitParseRoundTrip() {
        val document =
            sceneDocument("Nivel 1") {
                node("Player") {
                    position(0f, 1f, 0f)
                    component("Health") {
                        "hp" to 100
                        "regen" to 0.5
                        "alive" to true
                        "title" to "Hero"
                    }
                    node("Arm") {
                        position(0.5f, 1.4f, 0f)
                    }
                }
                prefab("enemy_basic", name = "Enemy1") {
                    position(5f, 0f, 0f)
                    override("root/Health.hp", 50)
                }
            }
        val text = SceneDslEmitter.emit(document)
        assertTrue(text.contains("scene(\"Nivel 1\")"))
        assertTrue(text.contains("prefab(\"enemy_basic\", name = \"Enemy1\")"))
        val parsed = SceneDslParser.parse(text)
        assertEquals(document, parsed)
        assertEquals(text, SceneDslEmitter.emit(parsed))
    }

    @Test
    public fun sceneDocumentInstantiationAndValidation() {
        val registry = PrefabRegistry(listOf(enemyPrefab()))
        val document =
            sceneDocument("Arena") {
                node("Spawn") {
                    position(1f, 0f, 0f)
                }
                prefab("enemy_basic", name = "Enemy1") {
                    position(5f, 0f, 0f)
                    override("root/Health.hp", 50)
                }
            }
        assertTrue(SceneDocumentInstantiator.validate(document, registry).isEmpty())
        val scene = SceneDocumentInstantiator.instantiate(document, registry)
        assertEquals("Arena", scene.name)
        val enemy = scene.root.findByName("Enemy1")!!
        assertEquals(5f, enemy.localTransform.position.x)
        assertTrue(scene.root.findByName("Weapon") != null)

        val broken =
            SceneDocument(
                name = "Broken",
                prefabInstances =
                    listOf(PrefabInstanceData("i1", "missing_prefab", "Ghost")),
            )
        assertTrue(SceneDocumentInstantiator.validate(broken, registry).isNotEmpty())
    }

    @Test
    public fun propertyValueCodec() {
        val values =
            listOf(
                PropertyValue.BoolValue(true),
                PropertyValue.IntValue(-42),
                PropertyValue.FloatValue(3.25),
                PropertyValue.StringValue("hola mundo; sí"),
                PropertyValue.Vec3Value(1f, 2f, 3f),
                PropertyValue.ColorValue(0xFF8800),
                PropertyValue.AssetRefValue("assets/a b.png"),
                PropertyValue.EnumValue("FAST"),
            )
        for (value in values) {
            assertEquals(value, PropertyValue.decode(value.encode()))
        }
    }
}
