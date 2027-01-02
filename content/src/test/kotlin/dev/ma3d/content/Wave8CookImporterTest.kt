package dev.ma3d.content

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Wave 8 importer/cook depth: binary FBX writer/parser round-trip,
 * cook bundle packing, cache eviction and plan serialization.
 *
 * Binary FBX verification is writer/parser round-trip against the
 * documented Kaydara container layout (no DCC-produced reference file
 * was available in this environment); geometry, transforms,
 * connections and compressed array properties must survive both the
 * 7400 (32-bit records) and 7500 (64-bit records) layouts.
 */
public class Wave8CookImporterTest {
    @Suppress("LongMethod") // FBX fixture document builder
    private fun sampleDocument(): List<FbxBinaryNode> {
        val geometry =
            FbxBinaryNode(
                name = "Geometry",
                properties =
                    listOf(
                        FbxBinaryProperty.ofLong(1001L),
                        FbxBinaryProperty.ofString("Geometry::Cube"),
                        FbxBinaryProperty.ofString("Mesh"),
                    ),
                children =
                    listOf(
                        FbxBinaryNode(
                            name = "Vertices",
                            properties =
                                listOf(
                                    FbxBinaryProperty.ofDoubleArray(
                                        doubleArrayOf(
                                            0.0,
                                            0.0,
                                            0.0,
                                            1.0,
                                            0.0,
                                            0.0,
                                            1.0,
                                            1.0,
                                            0.0,
                                            0.0,
                                            1.0,
                                            0.0,
                                            0.0,
                                            0.0,
                                            1.0,
                                            1.0,
                                            0.0,
                                            1.0,
                                        ),
                                    ),
                                ),
                        ),
                        FbxBinaryNode(
                            name = "PolygonVertexIndex",
                            properties =
                                listOf(
                                    FbxBinaryProperty.ofIntArray(
                                        intArrayOf(0, 1, 2, -4, 4, 5, -3),
                                    ),
                                ),
                        ),
                        FbxBinaryNode(
                            name = "LayerElementNormal",
                            children =
                                listOf(
                                    FbxBinaryNode(
                                        name = "Normals",
                                        properties =
                                            listOf(
                                                FbxBinaryProperty.ofDoubleArray(
                                                    DoubleArray(18) { if (it % 3 == 2) 1.0 else 0.0 },
                                                ),
                                            ),
                                    ),
                                ),
                        ),
                    ),
            )

        fun transformProperty(
            name: String,
            x: Double,
            y: Double,
            z: Double,
        ): FbxBinaryNode =
            FbxBinaryNode(
                name = "P",
                properties =
                    listOf(
                        FbxBinaryProperty.ofString(name),
                        FbxBinaryProperty.ofString("Lcl Translation"),
                        FbxBinaryProperty.ofString(""),
                        FbxBinaryProperty.ofString("A"),
                        FbxBinaryProperty.ofDouble(x),
                        FbxBinaryProperty.ofDouble(y),
                        FbxBinaryProperty.ofDouble(z),
                    ),
            )
        val model =
            FbxBinaryNode(
                name = "Model",
                properties =
                    listOf(
                        FbxBinaryProperty.ofLong(2002L),
                        FbxBinaryProperty.ofString("Model::Cube"),
                        FbxBinaryProperty.ofString("Mesh"),
                    ),
                children =
                    listOf(
                        FbxBinaryNode(
                            name = "Properties70",
                            children =
                                listOf(
                                    transformProperty("Lcl Translation", 1.0, 2.0, 3.0),
                                    transformProperty("Lcl Rotation", 0.0, 90.0, 0.0),
                                    transformProperty("Lcl Scaling", 2.0, 2.0, 2.0),
                                ),
                        ),
                    ),
            )
        val material =
            FbxBinaryNode(
                name = "Material",
                properties =
                    listOf(
                        FbxBinaryProperty.ofLong(3003L),
                        FbxBinaryProperty.ofString("Material::Steel"),
                        FbxBinaryProperty.ofString(""),
                    ),
            )
        val texture =
            FbxBinaryNode(
                name = "Texture",
                properties =
                    listOf(
                        FbxBinaryProperty.ofLong(4004L),
                        FbxBinaryProperty.ofString("Texture::SteelAlbedo"),
                        FbxBinaryProperty.ofString(""),
                    ),
                children =
                    listOf(
                        FbxBinaryNode(
                            name = "FileName",
                            properties = listOf(FbxBinaryProperty.ofString("textures/steel.png")),
                        ),
                    ),
            )
        return listOf(
            FbxBinaryNode(
                name = "FBXHeaderExtension",
                children =
                    listOf(
                        FbxBinaryNode(
                            name = "FBXVersion",
                            properties = listOf(FbxBinaryProperty.ofInt(7400)),
                        ),
                        FbxBinaryNode(
                            name = "Creator",
                            properties = listOf(FbxBinaryProperty.ofString("Ma3d test writer")),
                        ),
                    ),
            ),
            FbxBinaryNode(
                name = "Objects",
                children = listOf(geometry, model, material, texture),
            ),
            FbxBinaryNode(
                name = "Connections",
                children =
                    listOf(
                        FbxBinaryNode(
                            name = "C",
                            properties =
                                listOf(
                                    FbxBinaryProperty.ofString("OO"),
                                    FbxBinaryProperty.ofLong(1001L),
                                    FbxBinaryProperty.ofLong(2002L),
                                ),
                        ),
                        FbxBinaryNode(
                            name = "C",
                            properties =
                                listOf(
                                    FbxBinaryProperty.ofString("OO"),
                                    FbxBinaryProperty.ofLong(3003L),
                                    FbxBinaryProperty.ofLong(2002L),
                                ),
                        ),
                    ),
            ),
        )
    }

    @Test
    public fun fbxBinaryRoundTrips7400() {
        val bytes = FbxBinaryWriter.write(sampleDocument(), version = 7400)
        assertTrue(FbxBinaryImporter.isFbxBinary(bytes))
        val document = FbxBinaryImporter.parse(bytes)
        assertEquals(7400, document.version)
        assertEquals("Ma3d test writer", document.creator)
        assertEquals(1, document.meshes.size)
        val mesh = document.meshes[0]
        assertEquals(6, mesh.positions.size)
        // Quad (0,1,2,3) fans to 2 triangles, triangle (4,5,2) is 1.
        assertEquals(3, mesh.triangleCount)
        assertContentEquals(
            listOf(0, 1, 2, 0, 2, 3, 4, 5, 2),
            mesh.indices,
        )
        assertEquals(6, mesh.normals.size)
        assertEquals(1, document.models.size)
        val model = document.models[0]
        assertEquals("Cube", model.name)
        assertEquals(1f, model.translation.x)
        assertEquals(2f, model.translation.y)
        assertEquals(3f, model.translation.z)
        assertEquals(90f, model.rotationEulerDegrees.y)
        assertEquals(2f, model.scaling.x)
        assertEquals(listOf("Steel"), document.materialNames)
        assertEquals(listOf("textures/steel.png"), document.textureFileNames)
        assertEquals(2, document.connections.size)
        assertEquals(1001L, document.connections[0].childId)
        assertEquals(2002L, document.connections[0].parentId)
    }

    @Test
    public fun fbxBinaryRoundTrips7500WideRecords() {
        val bytes = FbxBinaryWriter.write(sampleDocument(), version = 7500)
        val document = FbxBinaryImporter.parse(bytes)
        assertEquals(7500, document.version)
        assertEquals(1, document.meshes.size)
        assertEquals(6, document.meshes[0].positions.size)
        assertEquals("Cube", document.models[0].name)
    }

    @Test
    public fun fbxBinaryCompressedArraysRoundTrip() {
        // A large repetitive vertex array compresses with zlib inside
        // the FBX array property; the parser must inflate it.
        val vertices = DoubleArray(3000) { (it % 7).toDouble() }
        val document =
            listOf(
                FbxBinaryNode(
                    name = "Objects",
                    children =
                        listOf(
                            FbxBinaryNode(
                                name = "Geometry",
                                properties =
                                    listOf(
                                        FbxBinaryProperty.ofLong(1L),
                                        FbxBinaryProperty.ofString("Geometry::Big"),
                                        FbxBinaryProperty.ofString("Mesh"),
                                    ),
                                children =
                                    listOf(
                                        FbxBinaryNode(
                                            name = "Vertices",
                                            properties = listOf(FbxBinaryProperty.ofDoubleArray(vertices)),
                                        ),
                                        FbxBinaryNode(
                                            name = "PolygonVertexIndex",
                                            properties =
                                                listOf(
                                                    FbxBinaryProperty.ofIntArray(intArrayOf(0, 1, -3)),
                                                ),
                                        ),
                                    ),
                            ),
                        ),
                ),
            )
        val bytes = FbxBinaryWriter.write(document, version = 7400)
        assertTrue(bytes.size < vertices.size * 8, "array was not compressed: ${bytes.size}")
        val parsed = FbxBinaryImporter.parse(bytes)
        assertEquals(1000, parsed.meshes[0].positions.size)
    }

    @Test
    public fun fbxBinaryRejectsGarbage() {
        assertFailsWith<ImportException> { FbxBinaryImporter.parse(byteArrayOf(1, 2, 3)) }
        val bytes = FbxBinaryWriter.write(sampleDocument(), version = 7400)
        val truncated = bytes.copyOf(bytes.size / 2)
        assertFailsWith<ImportException> { FbxBinaryImporter.parse(truncated) }
    }

    @Test
    public fun cookBundleRoundTripsAndVerifies() {
        val outputs =
            mapOf(
                "textures/steel" to ByteArray(5000) { (it % 251).toByte() },
                "meshes/cube" to "cube geometry bytes".repeat(50).encodeToByteArray(),
                "audio/theme" to ByteArray(100) { it.toByte() },
                "empty" to ByteArray(0),
            )
        val manifest =
            CookManifest(
                hashes = outputs.keys.associateWith { ContentHash.ofText(it) },
                toolVersion = "8",
            )
        val bundleBytes = CookBundleCodec.pack(outputs, manifest)
        assertTrue(CookBundleCodec.isBundle(bundleBytes))
        val bundle = CookBundleCodec.unpack(bundleBytes)
        assertEquals(outputs.keys.sorted(), bundle.ids)
        for ((id, data) in outputs) {
            assertContentEquals(data, bundle.read(id))
            assertEquals(manifest.hashes[id], bundle.entry(id)?.combinedHash)
        }
        // Compressible entries shrink; determinism: same input, same bytes.
        assertTrue(bundle.totalStoredBytes < bundle.totalOriginalBytes)
        assertContentEquals(bundleBytes, CookBundleCodec.pack(outputs, manifest))
        assertTrue(bundle.describe().contains("cook bundle: 4 entries"))
    }

    @Test
    public fun cookBundleRejectsCorruption() {
        val outputs = mapOf("a" to ByteArray(2000) { (it % 13).toByte() })
        val manifest = CookManifest(hashes = mapOf("a" to 42L))
        val bundleBytes = CookBundleCodec.pack(outputs, manifest)
        val corrupted = bundleBytes.copyOf()
        corrupted[40] = (corrupted[40].toInt() xor 0xFF).toByte()
        assertFailsWith<Exception> { CookBundleCodec.unpack(corrupted) }
        assertFailsWith<ImportException> { CookBundleCodec.unpack(bundleBytes.copyOf(30)) }
        assertFailsWith<ImportException> {
            CookBundleCodec.pack(outputs, CookManifest(hashes = emptyMap()))
        }
    }

    @Test
    public fun cookCacheEvictionRespectsBudgetAndPins() {
        val eviction = CookCacheEviction(maxBytes = 1000)
        eviction.record(1L, 400)
        eviction.record(2L, 400)
        eviction.record(3L, 400)
        assertEquals(1200L, eviction.totalBytes)
        // Least recently used (1) goes first.
        assertEquals(listOf(1L), eviction.previewEviction())
        assertEquals(listOf(1L), eviction.evictToBudget())
        assertEquals(800L, eviction.totalBytes)
        // Touching 2 makes 3 the LRU victim.
        eviction.touch(2L)
        eviction.record(4L, 400)
        assertEquals(listOf(3L), eviction.evictToBudget())
        // Pinned entries survive even over budget.
        eviction.pin(2L)
        eviction.record(5L, 900)
        val evicted = eviction.evictToBudget()
        assertTrue(2L !in evicted)
        assertTrue(eviction.contains(2L))
        assertEquals(400L, eviction.pinnedBytes)
    }

    @Test
    public fun cookPlanSerializerRoundTripsAndDiffs() {
        val graph =
            CookGraph(
                listOf(
                    CookAssetNode("tex", CookAssetKind.TEXTURE, byteArrayOf(1, 2, 3)),
                    CookAssetNode(
                        "mat",
                        CookAssetKind.MATERIAL,
                        byteArrayOf(4, 5),
                        dependencies = listOf("tex"),
                    ),
                ),
            )
        val cooker = IncrementalCooker(graph, toolVersion = "8")
        val firstPlan = cooker.plan(previous = null)
        val serialized = CookPlanSerializer.serialize(firstPlan)
        val parsed = CookPlanSerializer.parse(serialized)
        assertEquals(firstPlan.entries, parsed.entries)
        assertEquals(firstPlan.removedNodeIds, parsed.removedNodeIds)
        // Second plan against the first manifest: everything skips.
        val result = cooker.execute(firstPlan) { node -> node.sourceBytes }
        val secondPlan = cooker.plan(previous = result.manifest)
        assertTrue(secondPlan.toCook.isEmpty())
        val changes = CookPlanSerializer.diff(firstPlan, secondPlan)
        assertTrue(changes.any { it.contains("tex") && it.contains("SKIP_UNCHANGED") })
        // Bundle the cooked outputs end to end.
        val bundleBytes = CookBundleCodec.pack(result.outputs, result.manifest)
        val bundle = CookBundleCodec.unpack(bundleBytes)
        assertContentEquals(byteArrayOf(1, 2, 3), bundle.read("tex"))
    }
}
