package dev.ma3d.content

/**
 * Builds DCC-shaped binary FBX documents for tests and cook
 * diagnostics: the node layout Blender's exporter emits
 * (FBXHeaderExtension, GlobalSettings, Documents, Definitions,
 * Objects, Connections, Takes), a parented cube with layered
 * normals/UVs/materials, a textured material, and an animation
 * stack driving translation and rotation.
 *
 * The fixture is structural, not a byte copy of Blender output:
 * it exercises the same object/connection/property shapes the
 * scene importer must handle, round-tripped through
 * [FbxBinaryWriter] and [FbxBinaryImporter].
 */
public object FbxDccFixture {
    private fun node(
        name: String,
        properties: List<FbxBinaryProperty> = emptyList(),
        children: List<FbxBinaryNode> = emptyList(),
    ): FbxBinaryNode = FbxBinaryNode(name, properties, children)

    private fun string(value: String): FbxBinaryProperty = FbxBinaryProperty.ofString(value)

    private fun long(value: Long): FbxBinaryProperty = FbxBinaryProperty.ofLong(value)

    private fun int(value: Int): FbxBinaryProperty = FbxBinaryProperty.ofInt(value)

    private fun double(value: Double): FbxBinaryProperty = FbxBinaryProperty.ofDouble(value)

    private fun objectHeader(
        id: Long,
        name: String,
        className: String,
        subclass: String,
    ): List<FbxBinaryProperty> =
        listOf(
            long(id),
            string("$name\u0000\u0001$className"),
            string(subclass),
        )

    private fun property(
        name: String,
        type: String,
        values: List<FbxBinaryProperty>,
    ): FbxBinaryNode =
        node(
            "P",
            listOf(string(name), string(type), string(""), string("")) + values,
        )

    private fun vec3Property(
        name: String,
        x: Double,
        y: Double,
        z: Double,
    ): FbxBinaryNode = property(name, "Lcl Translation", listOf(double(x), double(y), double(z)))

    private fun colorProperty(
        name: String,
        r: Double,
        g: Double,
        b: Double,
    ): FbxBinaryNode = property(name, "ColorRGB", listOf(double(r), double(g), double(b)))

    private fun scalarProperty(
        name: String,
        value: Double,
    ): FbxBinaryNode = property(name, "double", listOf(double(value)))

    /**
     * A Blender-shaped scene: Root (Null) -> Cube (Mesh, textured
     * material, animated) with a child Lamp model, plus a second
     * material slot on the cube's top faces.
     */
    @Suppress("LongMethod") // declarative DCC fixture tree
    public fun blenderLike(version: Int = 7400): ByteArray {
        val cubeVertices =
            doubleArrayOf(
                -1.0,
                -1.0,
                -1.0,
                1.0,
                -1.0,
                -1.0,
                1.0,
                1.0,
                -1.0,
                -1.0,
                1.0,
                -1.0,
                -1.0,
                -1.0,
                1.0,
                1.0,
                -1.0,
                1.0,
                1.0,
                1.0,
                1.0,
                -1.0,
                1.0,
                1.0,
            )
        // Six quads; last index of each polygon is bitwise-not.
        val polygonIndices =
            intArrayOf(
                0,
                1,
                2,
                -4,
                5,
                4,
                7,
                -7,
                4,
                0,
                3,
                -8,
                1,
                5,
                6,
                -3,
                3,
                2,
                6,
                -8,
                4,
                5,
                1,
                -1,
            )
        val faceNormals =
            doubleArrayOf(
                0.0,
                0.0,
                -1.0,
                0.0,
                0.0,
                1.0,
                -1.0,
                0.0,
                0.0,
                1.0,
                0.0,
                0.0,
                0.0,
                1.0,
                0.0,
                0.0,
                -1.0,
                0.0,
            )
        val normalIndices = IntArray(24) { it / 4 }
        val uvs =
            DoubleArray(24 * 2) { index ->
                val corner = (index / 2) % 4
                if (index % 2 == 0) {
                    if (corner == 1 || corner == 2) 1.0 else 0.0
                } else {
                    if (corner >= 2) 1.0 else 0.0
                }
            }
        val geometry =
            node(
                "Geometry",
                objectHeader(1001, "Cube", "Geometry", "Mesh"),
                listOf(
                    node("Vertices", listOf(FbxBinaryProperty.ofDoubleArray(cubeVertices))),
                    node("PolygonVertexIndex", listOf(FbxBinaryProperty.ofIntArray(polygonIndices))),
                    node("Edges", listOf(FbxBinaryProperty.ofIntArray(intArrayOf(0, 1, 2, 3)))),
                    node(
                        "LayerElementNormal",
                        children =
                            listOf(
                                node("Version", listOf(int(101))),
                                node("Name", listOf(string(""))),
                                node("MappingInformationType", listOf(string("ByPolygonVertex"))),
                                node("ReferenceInformationType", listOf(string("IndexToDirect"))),
                                node("Normals", listOf(FbxBinaryProperty.ofDoubleArray(faceNormals))),
                                node("NormalsIndex", listOf(FbxBinaryProperty.ofIntArray(normalIndices))),
                            ),
                    ),
                    node(
                        "LayerElementUV",
                        children =
                            listOf(
                                node("Version", listOf(int(101))),
                                node("Name", listOf(string("UVMap"))),
                                node("MappingInformationType", listOf(string("ByPolygonVertex"))),
                                node("ReferenceInformationType", listOf(string("Direct"))),
                                node("UV", listOf(FbxBinaryProperty.ofDoubleArray(uvs))),
                            ),
                    ),
                    node(
                        "LayerElementMaterial",
                        children =
                            listOf(
                                node("Version", listOf(int(101))),
                                node("Name", listOf(string(""))),
                                node("MappingInformationType", listOf(string("ByPolygon"))),
                                node("ReferenceInformationType", listOf(string("IndexToDirect"))),
                                node("Materials", listOf(FbxBinaryProperty.ofIntArray(intArrayOf(0, 0, 0, 0, 1, 0)))),
                            ),
                    ),
                    node(
                        "Layer",
                        listOf(int(0)),
                        listOf(
                            node(
                                "LayerElement",
                                children =
                                    listOf(
                                        node("Type", listOf(string("LayerElementNormal"))),
                                        node("TypedIndex", listOf(int(0))),
                                    ),
                            ),
                        ),
                    ),
                ),
            )
        val rootModel =
            node(
                "Model",
                objectHeader(1000, "Root", "Model", "Null"),
                listOf(
                    node(
                        "Properties70",
                        children =
                            listOf(
                                vec3Property("Lcl Translation", 0.0, 1.0, 0.0),
                                vec3Property("Lcl Rotation", 0.0, 0.0, 0.0),
                                vec3Property("Lcl Scaling", 1.0, 1.0, 1.0),
                            ),
                    ),
                ),
            )
        val cubeModel =
            node(
                "Model",
                objectHeader(1002, "Cube", "Model", "Mesh"),
                listOf(
                    node(
                        "Properties70",
                        children =
                            listOf(
                                vec3Property("Lcl Translation", 2.0, 0.0, -3.0),
                                vec3Property("Lcl Rotation", 0.0, 90.0, 0.0),
                                vec3Property("Lcl Scaling", 1.0, 2.0, 1.0),
                                property("RotationOrder", "enum", listOf(int(0))),
                                property("Visibility", "Visibility", listOf(double(1.0))),
                            ),
                    ),
                    node("Shading", listOf(FbxBinaryProperty.ofBoolean(true))),
                    node("Culling", listOf(string("CullingOff"))),
                ),
            )
        val lampModel =
            node(
                "Model",
                objectHeader(1003, "Lamp", "Model", "Light"),
                listOf(
                    node(
                        "Properties70",
                        children =
                            listOf(
                                vec3Property("Lcl Translation", 0.0, 4.0, 0.0),
                                vec3Property("Lcl Rotation", 0.0, 0.0, 0.0),
                                vec3Property("Lcl Scaling", 1.0, 1.0, 1.0),
                            ),
                    ),
                ),
            )
        val material =
            node(
                "Material",
                objectHeader(2001, "CubeMaterial", "Material", ""),
                listOf(
                    node("Version", listOf(int(102))),
                    node("ShadingModel", listOf(string("phong"))),
                    node("MultiLayer", listOf(int(0))),
                    node(
                        "Properties70",
                        children =
                            listOf(
                                colorProperty("DiffuseColor", 0.8, 0.2, 0.1),
                                colorProperty("SpecularColor", 0.5, 0.5, 0.5),
                                colorProperty("EmissiveColor", 0.0, 0.0, 0.0),
                                scalarProperty("ShininessExponent", 32.0),
                                scalarProperty("Opacity", 1.0),
                            ),
                    ),
                ),
            )
        val topMaterial =
            node(
                "Material",
                objectHeader(2002, "TopMaterial", "Material", ""),
                listOf(
                    node("Version", listOf(int(102))),
                    node("ShadingModel", listOf(string("lambert"))),
                    node(
                        "Properties70",
                        children =
                            listOf(
                                colorProperty("DiffuseColor", 0.1, 0.7, 0.3),
                                scalarProperty("Opacity", 0.75),
                            ),
                    ),
                ),
            )
        val texture =
            node(
                "Texture",
                objectHeader(3001, "CubeTexture", "Texture", ""),
                listOf(
                    node("Type", listOf(string("TextureVideoClip"))),
                    node("Version", listOf(int(202))),
                    node("TextureName", listOf(string("CubeTexture"))),
                    node("FileName", listOf(string("/home/artist/textures/cube_diffuse.png"))),
                    node("RelativeFilename", listOf(string("textures/cube_diffuse.png"))),
                    node(
                        "Properties70",
                        children =
                            listOf(
                                property("CurrentTextureBlendMode", "enum", listOf(int(0))),
                                property("UVSet", "KString", listOf(string("UVMap"))),
                            ),
                    ),
                ),
            )
        val animation = animationObjects()
        val objects =
            node(
                "Objects",
                children =
                    listOf(geometry, rootModel, cubeModel, lampModel, material, topMaterial, texture) +
                        animation,
            )
        val connections =
            node(
                "Connections",
                children =
                    listOf(
                        connection("OO", 1000, 0),
                        connection("OO", 1002, 1000),
                        connection("OO", 1003, 1002),
                        connection("OO", 1001, 1002),
                        connection("OO", 2001, 1002),
                        connection("OO", 2002, 1002),
                        connection("OP", 3001, 2001, "DiffuseColor"),
                    ) + animationConnections(),
            )
        val header =
            node(
                "FBXHeaderExtension",
                children =
                    listOf(
                        node("FBXHeaderVersion", listOf(int(1003))),
                        node("FBXVersion", listOf(int(version))),
                        node("Creator", listOf(string("Blender (stable FBX IO) - 4.2.0"))),
                        node(
                            "SceneInfo",
                            listOf(string("SceneInfo::GlobalInfo"), string("UserData")),
                            listOf(
                                node("Type", listOf(string("UserData"))),
                                node("Version", listOf(int(100))),
                            ),
                        ),
                    ),
            )
        val globalSettings =
            node(
                "GlobalSettings",
                children =
                    listOf(
                        node("Version", listOf(int(1000))),
                        node(
                            "Properties70",
                            children =
                                listOf(
                                    property("UpAxis", "int", listOf(int(1))),
                                    property("UpAxisSign", "int", listOf(int(1))),
                                    property("FrontAxis", "int", listOf(int(2))),
                                    property("CoordAxis", "int", listOf(int(0))),
                                    scalarProperty("UnitScaleFactor", 100.0),
                                    scalarProperty("OriginalUnitScaleFactor", 100.0),
                                ),
                        ),
                    ),
            )
        val documents =
            node(
                "Documents",
                children =
                    listOf(
                        node("Count", listOf(int(1))),
                        node(
                            "Document",
                            listOf(long(4001), string("Scene"), string("Scene")),
                            listOf(node("RootNode", listOf(long(0)))),
                        ),
                    ),
            )
        val definitions =
            node(
                "Definitions",
                children =
                    listOf(
                        node("Version", listOf(int(100))),
                        node("Count", listOf(int(7))),
                        definition("Model", 3),
                        definition("Geometry", 1),
                        definition("Material", 2),
                        definition("Texture", 1),
                    ),
            )
        val takes =
            node(
                "Takes",
                children =
                    listOf(
                        node("Current", listOf(string("Take 001"))),
                        node(
                            "Take",
                            listOf(string("Take 001")),
                            listOf(
                                node("FileName", listOf(string("Take_001.tak"))),
                                node(
                                    "LocalTime",
                                    listOf(long(0), long(46186158000L * 2)),
                                ),
                                node(
                                    "ReferenceTime",
                                    listOf(long(0), long(46186158000L * 2)),
                                ),
                            ),
                        ),
                    ),
            )
        return FbxBinaryWriter.write(
            listOf(header, globalSettings, documents, definitions, objects, connections, takes),
            version = version,
        )
    }

    private fun definition(
        type: String,
        count: Int,
    ): FbxBinaryNode =
        node(
            "ObjectType",
            listOf(string(type)),
            listOf(node("Count", listOf(int(count)))),
        )

    private fun connection(
        type: String,
        child: Long,
        parent: Long,
        property: String? = null,
    ): FbxBinaryNode {
        val properties = mutableListOf(string(type), long(child), long(parent))
        if (property != null) properties += string(property)
        return node("C", properties)
    }

    private fun animationObjects(): List<FbxBinaryNode> {
        val second = 46186158000L

        fun curve(
            id: Long,
            name: String,
            times: LongArray,
            values: FloatArray,
        ): FbxBinaryNode =
            node(
                "AnimationCurve",
                objectHeader(id, name, "AnimationCurve", ""),
                listOf(
                    node("Default", listOf(double(values.first().toDouble()))),
                    node("KeyVer", listOf(int(4008))),
                    node("KeyTime", listOf(FbxBinaryProperty.ofLongArray(times))),
                    node("KeyValueFloat", listOf(FbxBinaryProperty.ofFloatArray(values))),
                    node(
                        "KeyAttrFlags",
                        listOf(FbxBinaryProperty.ofIntArray(IntArray(times.size) { 24840 })),
                    ),
                    node(
                        "KeyAttrRefCount",
                        listOf(FbxBinaryProperty.ofIntArray(IntArray(times.size) { 1 })),
                    ),
                ),
            )

        fun curveNode(
            id: Long,
            name: String,
        ): FbxBinaryNode =
            node(
                "AnimationCurveNode",
                objectHeader(id, name, "AnimationCurveNode", ""),
                listOf(
                    node(
                        "Properties70",
                        children =
                            listOf(
                                scalarProperty("d|X", 0.0),
                                scalarProperty("d|Y", 0.0),
                                scalarProperty("d|Z", 0.0),
                            ),
                    ),
                ),
            )
        return listOf(
            node(
                "AnimationStack",
                objectHeader(5001, "Take 001", "AnimationStack", ""),
                listOf(
                    node(
                        "Properties70",
                        children =
                            listOf(
                                property("LocalStart", "KTime", listOf(long(0))),
                                property("LocalStop", "KTime", listOf(long(second * 2))),
                            ),
                    ),
                ),
            ),
            node("AnimationLayer", objectHeader(5002, "BaseLayer", "AnimationLayer", "")),
            curveNode(5003, "AnimCurveNode::T"),
            curveNode(5004, "AnimCurveNode::R"),
            curve(5005, "AnimCurve::TX", longArrayOf(0, second, second * 2), floatArrayOf(2f, 4f, 2f)),
            curve(5006, "AnimCurve::TY", longArrayOf(0, second * 2), floatArrayOf(0f, 2f)),
            curve(5007, "AnimCurve::RY", longArrayOf(0, second * 2), floatArrayOf(90f, 270f)),
        )
    }

    private fun animationConnections(): List<FbxBinaryNode> =
        listOf(
            connection("OO", 5002, 5001),
            connection("OO", 5003, 5002),
            connection("OO", 5004, 5002),
            connection("OP", 5003, 1002, "Lcl Translation"),
            connection("OP", 5004, 1002, "Lcl Rotation"),
            connection("OP", 5005, 5003, "d|X"),
            connection("OP", 5006, 5003, "d|Y"),
            connection("OP", 5007, 5004, "d|Y"),
        )
}
