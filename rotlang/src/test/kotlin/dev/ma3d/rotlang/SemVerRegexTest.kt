package dev.ma3d.rotlang

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class SemVerRegexTest {
    @Test
    public fun semVerParseAndOrder() {
        val version = SemVer.parse("1.2.3-beta.1+build.5")!!
        assertEquals(1L, version.major)
        assertEquals(2L, version.minor)
        assertEquals(3L, version.patch)
        assertEquals(listOf("beta", "1"), version.prerelease)
        assertEquals("build.5", version.build)
        assertEquals("1.2.3-beta.1+build.5", version.toString())
        assertNull(SemVer.parse("1.2"))
        assertEquals(SemVer(1, 2, 3), SemVer.parse("v1.2.3"))
        assertNull(SemVer.parse("01.2.3"))
        assertTrue(SemVer.parse("1.0.0-alpha")!! < SemVer.parse("1.0.0")!!)
        assertTrue(SemVer.parse("1.0.0-alpha")!! < SemVer.parse("1.0.0-alpha.1")!!)
        assertTrue(SemVer.parse("1.0.0-alpha.1")!! < SemVer.parse("1.0.0-alpha.beta")!!)
        assertTrue(SemVer.parse("1.0.0-beta")!! < SemVer.parse("1.0.0-beta.2")!!)
        assertTrue(SemVer.parse("1.0.0-beta.2")!! < SemVer.parse("1.0.0-beta.11")!!)
        assertTrue(SemVer.parse("1.0.0-rc.1")!! < SemVer.parse("1.0.0")!!)
        assertEquals(
            0,
            SemVer.parse("1.0.0+a")!!.compareTo(SemVer.parse("1.0.0+b")!!),
        )
    }

    @Test
    public fun semVerBumps() {
        val version = SemVer(1, 2, 3)
        assertEquals(SemVer(2, 0, 0), version.bumpMajor())
        assertEquals(SemVer(1, 3, 0), version.bumpMinor())
        assertEquals(SemVer(1, 2, 4), version.bumpPatch())
        assertFalse(SemVer(1, 2, 3).isPrerelease)
        assertTrue(SemVer(1, 0, 0, listOf("rc")).isPrerelease)
    }

    @Test
    public fun versionRanges() {
        fun satisfies(
            range: String,
            version: String,
        ): Boolean = VersionRange.parse(range)!!.matches(SemVer.parse(version)!!)
        assertTrue(satisfies("1.2.3", "1.2.3"))
        assertFalse(satisfies("1.2.3", "1.2.4"))
        assertTrue(satisfies("^1.2.3", "1.9.0"))
        assertFalse(satisfies("^1.2.3", "2.0.0"))
        assertFalse(satisfies("^1.2.3", "1.2.2"))
        assertTrue(satisfies("^0.2.3", "0.2.9"))
        assertFalse(satisfies("^0.2.3", "0.3.0"))
        assertTrue(satisfies("^0.0.3", "0.0.3"))
        assertFalse(satisfies("^0.0.3", "0.0.4"))
        assertTrue(satisfies("~1.2.3", "1.2.9"))
        assertFalse(satisfies("~1.2.3", "1.3.0"))
        assertTrue(satisfies(">=1.0.0 <2.0.0", "1.5.0"))
        assertFalse(satisfies(">=1.0.0 <2.0.0", "2.0.0"))
        assertTrue(satisfies("1.2.x", "1.2.7"))
        assertFalse(satisfies("1.2.x", "1.3.0"))
        assertTrue(satisfies("1.x", "1.99.0"))
        assertTrue(satisfies("*", "9.9.9"))
        assertTrue(satisfies("1.2.3 - 2.3.4", "2.0.0"))
        assertFalse(satisfies("1.2.3 - 2.3.4", "2.3.5"))
        assertTrue(satisfies("^1.0.0 || ^2.0.0", "2.5.0"))
        assertFalse(satisfies("^1.0.0 || ^2.0.0", "3.0.0"))
        assertNull(VersionRange.parse("not-a-range!!"))
        assertTrue(VersionRange.parse("")!!.matches(SemVer(9, 9, 9)))
    }

    @Test
    public fun prereleaseRangeRule() {
        fun satisfies(
            range: String,
            version: String,
        ): Boolean = VersionRange.parse(range)!!.matches(SemVer.parse(version)!!)
        assertFalse(satisfies("^1.2.3", "1.5.0-beta"))
        assertTrue(satisfies("^1.2.3-beta", "1.2.3-rc"))
        assertTrue(satisfies(">=1.0.0-alpha", "1.0.0-beta"))
    }

    @Test
    public fun regexBasics() {
        assertTrue(RotRegex.of("a+b").matchesEntire("aaab"))
        assertFalse(RotRegex.of("a+b").matchesEntire("aaac"))
        assertEquals("123", RotRegex.of("\\d+").find("abc123def")?.value)
        assertEquals(
            listOf("12", "34"),
            RotRegex.of("\\d+").findAll("a12b34").map { it.value },
        )
        assertEquals("a##d", RotRegex.of("[bc]").replaceAll("abcd", "#"))
        assertEquals(listOf("a", "b", "c"), RotRegex.of(",\\s*").split("a, b,c"))
    }

    @Test
    public fun regexGroupsAndAlternation() {
        val match = RotRegex.of("(\\w+)@(\\w+)\\.com").find("mail ada@example.com end")!!
        assertEquals("ada@example.com", match.value)
        assertEquals("ada", match.groups[1])
        assertEquals("example", match.groups[2])
        assertTrue(RotRegex.of("cat|dog").matchesEntire("dog"))
        assertTrue(RotRegex.of("(?:ab)+").matchesEntire("ababab"))
        val named = RotRegex.of("(?<year>\\d{4})-(?<month>\\d{2})").find("2026-12")!!
        assertEquals("2026", named.namedGroups["year"])
        assertEquals("12", named.namedGroups["month"])
    }

    @Test
    public fun regexQuantifiers() {
        assertTrue(RotRegex.of("a{2,3}").matchesEntire("aa"))
        assertTrue(RotRegex.of("a{2,3}").matchesEntire("aaa"))
        assertFalse(RotRegex.of("a{2,3}").matchesEntire("a"))
        assertFalse(RotRegex.of("a{2,3}").matchesEntire("aaaa"))
        assertEquals("a", RotRegex.of("a+?").find("aaa")?.value)
        assertEquals("<b>", RotRegex.of("<.+?>").find("<b>bold</b>")?.value)
        assertTrue(RotRegex.of("colou?r").matchesEntire("color"))
        assertTrue(RotRegex.of("colou?r").matchesEntire("colour"))
    }

    @Test
    public fun regexClassesAnchorsFlags() {
        assertTrue(RotRegex.of("^\\s*\\S+\\s*$").matchesEntire("  word  "))
        assertTrue(RotRegex.of("[^0-9]+").matchesEntire("abc"))
        assertFalse(RotRegex.of("[^0-9]+").matchesEntire("ab1"))
        assertTrue(RotRegex.of("HELLO", "i").matchesEntire("hello"))
        assertTrue(RotRegex.of("^b", "m").containsMatch("a\nb"))
        assertTrue(RotRegex.of("a.b", "s").matchesEntire("a\nb"))
        assertFalse(RotRegex.of("a.b").matchesEntire("a\nb"))
        assertEquals(
            listOf("cat"),
            RotRegex
                .of("\\bcat\\b")
                .findAll("cat scatter cat")
                .map { it.value }
                .take(1),
        )
        assertTrue(RotRegex.of("[\\]]").matchesEntire("]"))
        assertTrue(RotRegex.of("\\.").matchesEntire("."))
    }

    @Test
    public fun regexReplaceWithGroups() {
        val swapped = RotRegex.of("(\\w+) (\\w+)").replaceAll("Ada Lovelace", "$2 $1")
        assertEquals("Lovelace Ada", swapped)
    }

    @Test
    public fun regexErrorsAndStepLimit() {
        assertTrue(RotRegex.compile("(unclosed") is RotRegex.CompileResult.Failed)
        assertTrue(RotRegex.compile("a{3,1}") is RotRegex.CompileResult.Failed)
        assertTrue(RotRegex.compile("[z-a]") is RotRegex.CompileResult.Failed)
        // Catastrophic backtracking must terminate via the step limit.
        val evil = RotRegex.of("(a+)+$")
        assertFalse(evil.matchesEntire("a".repeat(30) + "b"))
    }

    @Test
    public fun optionAndResult() {
        val some = RotOption.Some(3)
        assertEquals(RotOption.Some(6), some.map { it * 2 })
        assertEquals(RotOption.None, RotOption.none<Int>().map { value: Int -> value * 2 })
        assertEquals(3, some.orElse { 9 })
        val none: RotOption<Int> = RotOption.None
        assertEquals(9, none.orElse { 9 })
        assertEquals(RotOption.Some(3), RotOption.of(3))
        assertEquals(RotOption.None, RotOption.of<Int>(null))
        assertEquals(RotOption.None, some.filter { it > 5 })

        val ok: RotResult<Int, String> = RotResult.Ok(2)
        assertEquals(RotResult.Ok(4), ok.map { it * 2 })
        val err: RotResult<Int, String> = RotResult.Err("boom")
        assertEquals(RotResult.Err("boom"), err.map { value: Int -> value * 2 })
        assertEquals(2, ok.orElse { 9 })
        assertEquals(9, err.orElse { 9 })
        assertEquals(
            "ok:2",
            ok.fold({ "err:$it" }, { "ok:$it" }),
        )
        val caught = RotResult.catching { throw IllegalStateException("x") }
        assertTrue(caught is RotResult.Err)
    }

    @Test
    public fun hostRegistryExtras() {
        val registry = HostRegistry()
        HostDsl.intFunction(registry, "double", listOf("x")) { args -> args[0] * 2 }
        assertTrue(registry.isRegistered("double"))
        assertEquals(listOf("double"), registry.names())
        assertEquals(1, registry.size)
        assertEquals(emptyList(), registry.validate())
        assertEquals("double(x: Int) -> Int", registry.signatures().single().render())
        val module =
            HostModule("math").function(
                HostSignature("triple", listOf(HostParameter("x", "Int")), "Int"),
                HostFunctionDoc("triple", "math", "Triple it", "triple(x: Int) -> Int"),
            ) { args -> RotValue.IntValue((args[0] as RotValue.IntValue).value * 3) }
        val docs = module.installInto(registry)
        assertEquals(1, docs.size)
        assertTrue(registry.isRegistered("triple"))
        val copy = HostRegistry()
        copy.mergeFrom(registry)
        assertTrue(copy.isRegistered("double"))
        assertTrue(copy.unregister("double"))
        assertFalse(copy.isRegistered("double"))
        assertTrue("List" in KNOWN_TYPE_NAMES)
        assertTrue(isKnownTypeName("Int"))
        assertFalse(isKnownTypeName("Nope"))
    }
}
