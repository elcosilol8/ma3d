package dev.ma3d.content

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * ETC2/EAC decode vectors generated with texture2ddecoder, an
 * independent ETC2 decoder, from seeded random blocks covering
 * individual, differential, T, H and planar RGB modes plus
 * punchthrough, RGBA8 and EAC R/RG. Expected bytes are RGBA
 * row-major for the 4x4 block.
 */
public class Wave9Etc2VectorsTest {
    private fun hex(text: String): ByteArray = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun check(
        format: Etc2Format,
        vectors: List<Pair<String, String>>,
    ) {
        for ((blockHex, expectedHex) in vectors) {
            val decoded = Etc2Codec.decode(Etc2Texture(format, 4, 4, hex(blockHex)))
            assertEquals(expectedHex, decoded.rgba.joinToString("") { "%02x".format(it) }, "block $blockHex")
        }
    }

    @Test
    public fun etc2RgbReferenceVectors() {
        check(Etc2Format.RGB8, etc2RgbVectors)
    }

    @Test
    public fun etc2PunchthroughReferenceVectors() {
        check(Etc2Format.PUNCHTHROUGH_ALPHA1, etc2PunchthroughVectors)
    }

    @Test
    public fun etc2RgbaReferenceVectors() {
        check(Etc2Format.RGBA8, etc2RgbaVectors)
    }

    @Test
    public fun eacReferenceVectors() {
        check(Etc2Format.EAC_R11, eacRVectors)
        check(Etc2Format.EAC_RG11, eacRgVectors)
    }

    @Test
    public fun vectorsCoverAllRgbModes() {
        val modes = etc2RgbVectors.map { Etc2Analyzer.classifyRgb(hex(it.first)) }.toSet()
        assertTrue(modes.size >= 4, "modes=$modes")
    }

    private val etc2RgbVectors: List<Pair<String, String>> =
        listOf(
            "59d6c3c5ef3b5c37" to
                "007362ff007362ff34bcabffbfffffff007362ff007362ff34bcabff34bcabffaa7744" +
                "ff9e6b38ff885522ff885522ff94612eff9e6b38ff885522ff94612eff",
            "4a7c81b96fd11be5" to
                "002738ff2c5f70ff002738ff94c7d8ff5c8fa0ff94c7d8ff002738ff2c5f70ffffff7b" +
                "ff406200ff89ab00ff89ab00ffcbed32ff406200ff406200ffcbed32ff",
            "e059018c8ff529a0" to
                "dc4300ffdc4300ff006f00ff0da61effff6712ffb21900ff008c04ff2ac33bffdc4300" +
                "ffdc4300ff008c04ff0da61effff6712ffb21900ff006f00ff008c04ff",
            "dceef6248136c698" to
                "e2f3ffffccddeeffc7e961ffd1f36bffd8e9faffd8e9faffddff77ffd1f36bffd8e9fa" +
                "ffe2f3ffffddff77ffddff77ffeeffffffeeffffffd1f36bffbbdd55ff",
            "6c00edf4a19a27ae" to
                "952fffff3700bfff7c008dffe418f5ff000037ffffb7ffffff50ffff7c008dffffb7ff" +
                "ff952fffffff50ffffe418f5ff000037ff000037ffe418f5ffb400c5ff",
            "0844c07412b16fdd" to
                "001aa2ff001aa2ffd89450ff702c00ff0d51d9ff0037bfff380000ffd89450ff2a6ef6" +
                "ff2a6ef6ffd89450ffd89450ff2a6ef6ff001aa2ffd89450ffa05c18ff",
            "6ca6c95ea3653cbd" to
                "4e88b1ff88c2ebff1b65a7ffffffffff74aed7ff4e88b1ff1b65a7ff00001fff4e88b1" +
                "ff629cc5ffffffffff79c3ffff88c2ebff88c2ebffffffffff1b65a7ff",
            "c50bc87a057be65f" to
                "9c00a4ff9c00a4ff8c00adffce42efff9c00a4ffb900c1ffff8bffffff8bfffff032f8" +
                "ff9c00a4ff430064ffff8bffff9c00a4ffd315dbffce42efffff8bffff",
            "423fee5bda769c53" to
                "5f56ffff251cd2ff4b42f8ff251cd2ff251cd2ff3930e6ff3930e6ff4b42f8ff3110bd" +
                "ff000074ffbc9bffff3110bdff7352ffff7352ffff000074ff000074ff",
            "246db17714a04374" to
                "2e78c2ff4b95dfff4b95dfff145ea8ff2e78c2ff00418bff4b95dfff2e78c2ff50a2ff" +
                "ff50a2ffff003aa5ff50a2ffff186ad5ff003aa5ff186ad5ff186ad5ff",
            "2b53444fdb1f68f6" to
                "204939ff0c3525ff204939ff204939ff0c3525ff466f5fff204939ff466f5fff184100" +
                "ff6c954bff4f782eff184100ff355e14ff6c954bff184100ff355e14ff",
            "5891a6170998b072" to
                "5c96a7ff528c9dff5892a3ff629cadff629cadff629cadff5c96a7ff629cadff72b4ac" +
                "ffaaece4ff72b4acff72b4acff42847cff42847cff42847cffaaece4ff",
            "0d3a0c7a38ea21c9" to
                "17e38eff5533aaff17e38eff00cc77ff00cc77ff00cc77ff5533aaff00b560ff5533aa" +
                "ff00b560ff5533aaff5533aaff00b560ff00b560ff00cc77ff5533aaff",
            "14b0f85ea09e54fb" to
                "ffb17effd65f2cff88bb00ffffb17effd65f2cffffb17eff88bb00ffff8855ffff8855" +
                "ffffb17effffb17effffb17effd65f2cffd65f2cff88bb00ffff8855ff",
            "063e8e7682e717c7" to
                "7de36cff2233eeff93f982ff93f982ff7de36cff88ee77ff7de36cff2233eeff7de36c" +
                "ff7de36cff93f982ff2233eeff2233eeff7de36cff2233eeff88ee77ff",
            "fbf1a383ddb5aa95" to
                "a42d82ffa42d82ffaa3388ffaa3388ffffff11ffaa3388ffb0398effb0398effa42d82" +
                "ffffff11ffaa3388ffaa3388ffffff11ffa42d82ffa42d82ffa42d82ff",
            "fb348ca65cecaf2a" to
                "ff3344ffff3344ff93d7b5ff88ccaaff93d7b5ff7dc19fff93d7b5ff93d7b5ff88ccaa" +
                "ff88ccaaff7dc19fff88ccaaff7dc19fff88ccaaff7dc19fff93d7b5ff",
            "1493b303fa25774b" to
                "b52d00ff889933ffc13906ffb52d00ffc13906ffbb3300ffb52d00ffb52d00ffbb3300" +
                "ffc13906ffc13906ffb52d00ffc13906ff889933ffbb3300ffbb3300ff",
            "0c049293bad336ad" to
                "931c93ff992299ff440044ff931c93ff992299ff9f289fff931c93ff931c93ff9f289f" +
                "ff992299ff9f289fff440044ff9f289fff931c93ff992299ff992299ff",
            "fb390b4350b28f08" to
                "ff3399ff00bb44ff06c14aff00bb44ff00bb44ff00bb44ff06c14affff3399ffff3399" +
                "ffff3399ff06c14aff00bb44ff06c14aff00bb44ff06c14aff06c14aff",
            "0e1edb1b25828329" to
                "fddb31ff6611eeffbd9b00ff6611eeffddbb11fffddb31fffddb31ffddbb11ff6611ee" +
                "ff6611eeffddbb11ff6611eefffddb31ffddbb11ff6611eefffddb31ff",
            "0e0b699a8249d721" to
                "4f8282ff6600bbff7db0b0ff7db0b0ff6600bbff7db0b0ff4f8282ff6600bbff6600bb" +
                "ff669999ff7db0b0ff7db0b0ff669999ff6600bbff6600bbff4f8282ff",
            "57f9dbc73435236c" to
                "e4a0b1ffe4a0b1ff81d692ffe4a0b1ffd3ffe4ff924e5fff81d692ff924e5fff924e5f" +
                "ff81d692ffe4a0b1ffd3ffe4ff81d692ffd3ffe4ffd3ffe4ffd3ffe4ff",
            "9704a9cb470acc79" to
                "17e306ff17e306ff603ea4ff2df91cff603ea4ff17e306ff603ea4ff2df91cff2df91c" +
                "ff17e306ff4a288eff4a288eff4a288eff2df91cff17e306ff17e306ff",
            "4f1cb0e24e153e2d" to
                "600bc6ff6c17d2ff9fff9fff93f993ff9fff9fff93f993ff600bc6ff93f993ff600bc6" +
                "ff9fff9fff600bc6ff6c17d2ff93f993ff9fff9fff600bc6ff9fff9fff",
            "1bfaa947ce5e5386" to
                "5ca0ffff7e4bb1ff0a4eb4ff0a4eb4ff2c005fff5ca0ffff2c005fff5ca0ffff2c005f" +
                "ff7e4bb1ff7e4bb1ff2c005fff7e4bb1ff0a4eb4ff7e4bb1ff7e4bb1ff",
            "1904d9b61fe3322d" to
                "a41c4fff4a3928ffd24a7dffa41c4fffd24a7dffa41c4fffa41c4fff1c0b00ff1c0b00" +
                "ffd24a7dffd24a7dff4a3928ff1c0b00ffd24a7dffd24a7dff4a3928ff",
            "e014d957022d44d4" to
                "fb62eaff8c0000ffff5151ffff5151ffff5151fffb62eafffb62eaffff5151ff7b006a" +
                "ff8c0000ff8c0000ff8c0000fffb62eaff8c0000ffff5151ffff5151ff",
            "2c15fc3f5c9b3089" to
                "d65f4effffb1a0ff7ec25cffd65f4effffb1a0ff7ec25cff7ec25cff2c700aff7ec25c" +
                "ff7ec25cffffb1a0ffffb1a0ffd65f4effd65f4effffb1a0ff7ec25cff",
            "5c15a30b449f1fdb" to
                "345601ff345601ffab8923ffab8923ff345601ffcba943ffab8923ffcba943ff547621" +
                "ffab8923ff345601ff547621ff345601ff345601ffab8923ffcba943ff",
            "2ef97aa77ba4558b" to
                "2cb481ff7effd3ffd62c1bffd62c1bff2cb481ffff7e6dffff7e6dffff7e6dffff7e6d" +
                "ff7effd3ff2cb481ffd62c1bff2cb481ffd62c1bffff7e6dff7effd3ff",
            "7c157b7a9395c4a2" to
                "ff6cffffff6cffffff6cffffff6cfffff9931cfff9931cffff6cffffff9f28ffff6cff" +
                "ffff9f28fff9931cfff9931cffff9f28fff960f9ffff9f28fff960f9ff",
            "fec5fb8385bbbb4c" to
                "ff44ffffc054f7ff8265efff4375e7ffdd6acbff9e7ac3ff5f8abbff209bb3ffba9098" +
                "ff7ba090ff3db088ff00c080ff98b564ff59c65cff1ad654ff00e64cff",
            "7526077e50aaf7cc" to
                "eba718ffef9127fff37c37fff76646ffc8ad1effcc972dffd0823dffd46c4cffa4b324" +
                "ffa89d33ffac8843ffb07252ff81b92aff85a339ff898e49ff8d7858ff",
            "167a0dee36cf57d7" to
                "2c7a2cff58693aff845849ffaf4757ff5c8b38ff887a47ffb36955ffdf5863ff8c9d45" +
                "ffb78c53ffe37b61ffff6a6fffbbae51ffe79d5fffff8c6dffff7b7cff",
            "40e60503bbfa746d" to
                "826608ff637b46ff439184ff24a6c1ff757534ff558b71ff36a0afff16b5edff68855f" +
                "ff489a9dff29afdbff09c4ffff5a948bff3ba9c8ff1bbeffff00d4ffff",
            "968e157fadcc36de" to
                "2c0e49ff613671ff965e98ffca85c0ff433855ff77607dffac88a4ffe1b0ccff596361" +
                "ff8e8a89ffc3b2b0fff7dad8ff708d6dffa4b595ffd9dcbcffffffe4ff",
            "2e76eb7a295fbf49" to
                "5d7638ff836356ffa84f73ffce3c91ff849733ffa98451ffcf706efff45d8cffaab92e" +
                "ffd0a54cfff59269ffff7e87ffd1da29fff6c647ffffb364ffff9f82ff",
            "cbbf0e776ec69689" to
                "96bfb2ffacab9effc3978affd98275ffa5bd8fffbca87affd29466ffe88052ffb5ba6b" +
                "ffcba657ffe19243fff77d2effc4b848ffdaa333fff08f1fffff7b0bff",
            "51541497ba202cf1" to
                "a2d545ff85cf38ff67c82bff4ac21dff7bb966ff5db358ff40ac4bff22a63eff539e86" +
                "ff369779ff18916cff008a5eff2c82a7ff0e7b99ff00758cff006e7fff",
            "57f7f2f7176dcb8a" to
                "aef7d7ffbebfcfffcf87c7ffdf4ebeffb1d0abffc198a3ffd2609bffe22893ffb4aa80" +
                "ffc47177ffd5396fffe50167ffb78354ffc74b4cffd81243ffe8003bff",
            "8e6bf99b30642503" to
                "1c6aefff225cbfff284d90ff2e3f60ff375ab6ff3d4b87ff433d57ff492e27ff51497e" +
                "ff573b4eff5d2c1eff631e00ff6c3945ff722a15ff781c00ff7e0d00ff",
        )
    private val etc2PunchthroughVectors: List<Pair<String, String>> =
        listOf(
            "0ca415998df7f0f4" to
                "11559900003579ff115599003175b9ff11559900003579ff44aa44ff3175b9ff003579" +
                "ff003579ff115599003175b9ff44aa44ff003579ff11559900003579ff",
            "f3e1d5cb0d735670" to
                "dd55ccffbd35acffdd55ccfffd75ecffdd55ccffbd35acfffd75ecffbbee11ffbbee11" +
                "ffbd35acffbd35acfffd75ecffbbee11ffbbee11ffdd55ccffbbee11ff",
            "50c368f880ee7a40" to
                "52c66bff52c66bff52de6bffbcffd5ff52c66b0052c66b00bcffd5ffbcffd5ff52c66b" +
                "00000f00ff52de6bffbcffd5ff52c66b0052c66b00bcffd5ff52de6b00",
            "8bcc40a542352585" to
                "3c7e00ff8cce4200dcff92ff8cce42ff8cce42ff8cce42008cce4200dcff92ff949c31" +
                "ffa5ad42ffb6be53ffa5ad4200a5ad42ffb6be53ffa5ad42ffa5ad42ff",
            "45cae1280b94132c" to
                "42cee7ff42cee7000cc1d2ff46fbffff42cee7ff53dff8ff0cc1d2ff29deefff31bdd6" +
                "ff42cee7ff29deefff29deefff53dff8ff42cee70029deef0029deefff",
            "19430739fa6c2a14" to
                "30c39aff41d181ff53df67ff64ed4eff46a688ff57b46eff68c255ff79d03bff5b8a76" +
                "ff6c985cff7ea643ff8fb429ff716d63ff827b4aff938930ffa49717ff",
            "6643eb5683c00719" to
                "cf42baffc652c4ffbd63cfffb373d9ff9b40a5ff9250afff8960b9ff8070c4ff683d90" +
                "ff5e4d9aff555ea4ff4c6eaeff343b7aff2b4b85ff215b8fff186b99ff",
            "efd52b2d6d3fcdec" to
                "efd62900efd62900dec518ffefd629ffefd62900dec518ffefd629ffefd62900bd9318" +
                "ffffe76cffbd9318ffbd9318ffbd9318ffffe76cffbd9318ffffe76cff",
            "c6d109223bd8cf00" to
                "cbdb0dffc1d103ffadd608ffb3dc0effcbdb0dffcbdb0dffadd608ffb3dc0effcbdb0d" +
                "ffc1d103ffbde618ffbde618ffc1d103ffc1d103ffadd608ffbde618ff",
            "3e197a38ff3366e4" to
                "39187b0039187b0029218c0029218c0039187b0028076aff000022ff000022ff4a298c" +
                "ff4a298cff000022ff000022ff39187bff4a298cff29218c0029218c00",
            "410e2a1817e8f5e8" to
                "8e28d2ff8e28d2ff4f3e2dff4f3e2dff8e28d2ff4f3e2dff5b4a3900821cc6ff8e28d2" +
                "ff4f3e2dff4f3e2dff821cc6ff4f3e2dff4f3e2dff8e28d2ff821cc6ff",
            "bb3cd84a71e08c7f" to
                "da56fbffda56fbffcd0fd5ffcd0fd5ffda56fbffa01cc1ffdf21e7ffcd0fd5ffda56fb" +
                "ffa01cc1fff335fbffcd0fd5ffda56fbffb430d5fff335fbfff335fbff",
            "211fdaee139be2d9" to
                "000027ff000027ff1c03e2ff1c03e2ff0000afff5047ffff0000c5ff533affff5047ff" +
                "ffd8cfffff361dfcff533affff000027ff000027ff361dfcff533affff",
            "51df2ccd4435bcee" to
                "52de290052de290052de29ffbcff93ffbcff93ff007400ff52de29ffbcff93ff30ac00" +
                "ff84ff32ff30ac00ff5ad6080084ff32ff84ff32ff84ff32ff84ff32ff",
            "0f3fee1465401a0b" to
                "1041f7ff0839efff0031de005081ffff1041f7ff0839efff5081ffff0031de000839ef" +
                "ff0839ef000031de000031de001041f7ff0839efff5081ffff0031deff",
            "a39f81c9580a0a99" to
                "ffffeeffffffeeffa59c84ffa59c8400a59c8400a59c84ffffffeeffa59c84ffbd948c" +
                "ffbd948cffbd948cffbd948c00a0776fffdab1a9ffa0776fffbd948cff",
        )
    private val etc2RgbaVectors: List<Pair<String, String>> =
        listOf(
            "bef8125f84b1801c8e36be44615288ea" to
                "913cc4a07f2ab2ffe961e9fff36bf3a06b169ecda550d8fff36bf3cde961e9a0913cc4" +
                "cd6b169ea0f36bf328e961e928a550d8ffa550d8cdff77ffa0ff77ffcd",
            "0055f0b4ad42a7423a6ccefb2ba31e6b" to
                "00001732689afd000a3c9f00f0ffff000000170a00001700000017000a3c9f1e6b6bde" +
                "00b4b4ff1eb4b4ff1e6b6bde00b4b4ff0029299c1e000053006b6bde00",
            "efc0b10f414aefcec34e99298f0f9cc6" to
                "c73f94ffd1499effc73f9483dd55aaffbb3388ffd1499effc73f9483d1499eff16d17c" +
                "8350ffb6cb16d17cff3cf7a2a72ae590cb50ffb6a716d17cff16d17cff",
            "f0d4cf07fbee1cf682dc54d9cca42e97" to
                "f2ffbffff2ffbf54a9fe76ffa9fe76fff2ffbf5467bc34fff2ffbf54f2ffbf54006200" +
                "ff43ed65ff006200ff01ab23ff43ed65c900620054006200a201ab23ff",
            "96d6c56b94a883ffc1df5eaa0fd35e1d" to
                "768e0af1768e0ae4c5cd41e4ebf3673baec6423bdef672f1b1b92d2ed7df53ffffffaa" +
                "2eaec6422eb1b92d3bebf367ffffffaaf1aec642bdb1b92d62d7df53ff",
            "ea1469863c89d8641f2b5e4e7a412743" to
                "000c3dde213263de3a6c74ec03353dec354677e2213263e7001820e2001820e4213263" +
                "de000c3df53a6c74de03353dec213263e7213263ec03353def1d4f57ec",
            "41d3fff5a4f795297f7aa4bfdc306550" to
                "9393bddd2b2b5500cbcbf5dd63638d009393bddd63638d829393bd68cbcbf54ea2bbb3" +
                "ddffffff4e000000dd00000068a2bbb3dda2bbb34e445d550d445d550d",
            "e9ba9a1ae357ac92dd7bc09043cd517d" to
                "a13b90f4ffb3ffffa17f0091fff73cffef89deffffb3ff7bcba900ffefcd1291a13b90" +
                "f4a13b90f4efcd12ffa17f0091a13b90bdcb65ba7befcd1291efcd1291",
            "8235b9f9de9d13466ee72c75983a804b" to
                "90ff4c9459e1158873fb2f8859e1156d3cc4009a59e115a073fb2fa073fb2f94ff8fe4" +
                "61ffc7ff61ff8fe467ff8fe4799e277ca0ff8fe49ad65fb46d9e277c9a",
            "b019e716da2d12791e9dc67a31b59d5b" to
                "00729cb900729ca6001a4bab001a4bab42c6f0ab0b8fb9a629a5d6a6006394ab0b8fb9" +
                "b742c6f0a672eeffa829a5d6b942c6f0ab0b8fb9a872eeffab72eeffab",
            "2beeb8d30cd2f15212b7de5ffbc6b3b0" to
                "19bee7712dd2fb000098c18d0098c10007acd58d2dd2fb550098c1550098c171007e9f" +
                "00007e9f0050dcfd71007e9f0050dcfd7100001755007e9f9b00001700",
            "7cc77bc00274c15eaceb1250d3ccbdee" to
                "b3f71a00b3f71a58907f0000907f0058c7ff2ed0c7ff2e58baa910acfff75eac8dd100" +
                "f48dd10058fff75e40baa910008dd100948dd1001cfff75e94907f00d0",
            "0d3bc012dd50d8b54c74e1ca29d93289" to
                "00097d1f2952c6002049e600466fff106b94ff076b94ff00466fff100c35d2006b94ff" +
                "072952c600325bf800325bf81f00097d0000097d192049e619325bf819",
            "2982c91aa2449d4e6f93488130d32158" to
                "548732612a5d0849a2d58000548732615487320078ab560078ab56012a5d0849ff358a" +
                "00f72b8031ff358a01ff358a01ff3b9001fd318600ff358a01ff358a61",
            "79088d0710d82a39c334ad6f0b0f279f" to
                "9c078379f05bd7799c078379d33eba799c078379d33eba799c078379f05bd779b4006a" +
                "79eb1da179ff3abe79eb1da179b4006a79ff3abe79d1038779eb1da179",
            "6ebd2cb35efec401a1820c3187aa5c06" to
                "af8d0558af8d0558a58300d1bb99114d99770000a5830079a58300d1af8d05634d5eff" +
                "582334de00000090794d5eff630010ba000010ba844d5eff6e0010ba58",
        )
    private val eacRVectors: List<Pair<String, String>> =
        listOf(
            "64bb1e172a93c97c" to
                "4e0000ff000000ff6f0000ff6f0000ffc70000ff6f0000ff6f0000ff900000ff6f0000" +
                "ff900000ffc70000ffc70000ff2d0000ff170000ff6f0000ff6f0000ff",
            "886a59c0c45de82e" to
                "580000ff7c0000ff580000ff8e0000ffb20000ff4c0000ffbe0000ff7c0000ff4c0000" +
                "ff7c0000ff4c0000ff9a0000ff8e0000ff8e0000ffb20000ffb20000ff",
            "1ef4811fb393b911" to
                "3c0000ffc30000ff3c0000ff3c0000ff000000ff870000ff3c0000ff3c0000ff000000" +
                "ff870000ffc30000ff000000ff000000ff000000ff000000ff000000ff",
            "bc161d89b5602862" to
                "b80000ffbf0000ffb10000ffbf0000ffc60000ffc30000ffb80000ffb50000ffb10000" +
                "ffc30000ffb80000ffbf0000ffb80000ffc20000ffb40000ffb40000ff",
            "dcd1247f95cf2edb" to
                "810000ffff0000ffff0000ffff0000ff810000ffff0000ff330000ff330000ffb50000" +
                "ff5a0000ffff0000ff330000ffff0000ffff0000ff5a0000ff330000ff",
            "7f5fb479d3e0fc66" to
                "930000ff890000ffa70000ff9d0000ff930000ffa70000ff700000ff660000ff700000" +
                "ff5c0000ff660000ff890000ffa70000ff520000ffa70000ff9d0000ff",
            "20025d9b4d1de1e6" to
                "1f0000ff210000ff200000ff200000ff220000ff210000ff220000ff220000ff1e0000" +
                "ff1f0000ff1e0000ff200000ff1f0000ff210000ff210000ff210000ff",
            "992f194b748e1831" to
                "930000ffa10000ff9d0000ff9d0000ffa50000ffa10000ff870000ff930000ff8b0000" +
                "ffa50000ff9d0000ffa50000ff9d0000ff9d0000ff8f0000ff8f0000ff",
            "2ca9469a0a460b30" to
                "000000ff540000ff000000ff540000ff000000ff180000ff000000ff360000ff540000" +
                "ff000000ff360000ff720000ff000000ff000000ff180000ff180000ff",
            "20658a4456f4e039" to
                "2c0000ff000000ff5c0000ff0e0000ff000000ff000000ff440000ff0e0000ff2c0000" +
                "ff000000ff000000ff5c0000ff2c0000ff500000ff500000ff000000ff",
            "7e4c0d500c83ebb0" to
                "720000ff720000ff860000ff8a0000ff560000ff720000ff720000ff960000ff620000" +
                "ff6e0000ffa20000ff960000ff8a0000ff860000ff960000ff720000ff",
            "3d856f7927111c45" to
                "000000ff4d0000ff250000ff7d0000ff000000ff4d0000ff4d0000ff050000ff7d0000" +
                "ff4d0000ff000000ff250000ff8d0000ff8d0000ff050000ff6d0000ff",
        )
    private val eacRgVectors: List<Pair<String, String>> =
        listOf(
            "4c4f828b40fb0143cb6b81c78286e1e5" to
                "54d100ff5c8f00ff6cd100ff40bf00ff40bf00ff5cef00ff64ad00ff5cff00ff5c8f00" +
                "ff40bf00ff64e300ff40d100ff40d100ff40a100ff40ef00ff28e300ff",
            "fd3e9f33eefc519d59210c9816d6fbc6" to
                "ff5300ffeb5d00ffff6b00fff16500ffff3f00ffff5300ffff6500ffff7100ffff4b00" +
                "ffff4500fff16500ffe25300ffe24b00ffff6b00ffff7100ffff6b00ff",
            "79dde651e3dbe164f2f6bd9b5d03f0e6" to
                "eeff00ff6cff00ff93b600ff6cb600ff5fff00ffeeff00ff93b600ff864d00ff794d00" +
                "ff794d00ffeeff00ff79ff00ff868900ff00ff00ff93ff00ff79ff00ff",
            "06f4285048710d83277a927a0dae9b2e" to
                "002e00ff003c00ff003c00ff6f3c00ff002e00ff001900ff240000ff6f2e00ff002e00" +
                "ff000b00ff003c00ff003c00ff516600ff003c00ff000b00ff005800ff",
            "cb9278f0b28572d3618c24ef8e0dee0a" to
                "564100ffb9a900ffd44900ff9ea900ffff4100ff839100ff9e1100ff564900ff9e4100" +
                "ffff4100ff831100ff834100ffff9100ff839100ffff9100ff562900ff",
            "3fa1a79b971185fcd8e93161ba72bd6d" to
                "7b9200ff7bbc00ff214c00ff00ff00ff00e600ff99ff00ff53e600ffb7ff00ffb76800" +
                "ff00ff00ff00ff00ffb7ff00ff00ff00ffb76800ff214c00ff53ff00ff",
            "cbebcdd965402c09809c3163b51ab795" to
                "ff5c00ffd95c00ff696500ffff2600ff3f9200ffffb600ffafb600ffafb600ff3f4100" +
                "ffd9b600ffaf9b00ff854100ffffb600ffff9b00ff692600ff859b00ff",
            "7dcabbb3f6bcf35735a501624728a36d" to
                "a11700ff4d0000ffa10000ff4d0000ffd11700ffe90000ffe90000ffa17100ffe90000" +
                "ffd11700ff4d0000ff1d7100ff058500ffd19900ffe90000ffe97100ff",
            "77c4271a188fd86794cc5f485b64040a" to
                "2f4000ffb3ac00ff8f1c00ff8f4000ff2fff00ff536400ff006400ff2f7000ffcbdc00" +
                "ff001c00fffb7000ff8f6400ff2fac00ff531c00ffb37000fffb4000ff",
            "33b6fb57b320b0805c6b5b9793fee67f" to
                "a13200ff002000ff009200ff072000ff808000ff808000ff079200ff003e00ff809200" +
                "ff803200ff007400ff079200ff753e00ff002000ff008000ff079200ff",
            "5cb0c6a92d06e57ff253ac0a8bc4c75e" to
                "b4ff00ff72ff00ff3bff00ff00b100ff1ab100ff72d400ff1ade00ff93ff00ff93e800" +
                "ff93de00ff93de00fff6b100ff00e800ff93b100ffb4f700fff6ff00ff",
            "41048dce3daa33de43169a5e27820445" to
                "414600ff424d00ff424600ff403b00ff404a00ff413f00ff403f00ff423c00ff404600" +
                "ff424600ff414600ff403f00ff414900ff424d00ff403f00ff424900ff",
        )
}
