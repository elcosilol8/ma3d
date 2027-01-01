package dev.ma3d.sample

import dev.ma3d.rotlang.RotValue

/*
 * Wave-7 accessors for [HelloRotTutorial]: the lesson system lives in
 * `hello/tutorial.rot` (chapter 9); these only report script globals
 * and expose the script call entry point tests use.
 */

public fun HelloRotTutorial.lessonsDone(): Long = longGlobal("lessonsDone")

public fun HelloRotTutorial.burstsUsed(): Long = longGlobal("burstsUsed")

public fun HelloRotTutorial.roundsFinished(): Long = longGlobal("roundsFinished")

public fun HelloRotTutorial.call(
    name: String,
    vararg args: RotValue,
): RotValue = callScript(name, *args)

public fun HelloRotTutorial.difficulty(): Long = longGlobal("difficulty")

public fun HelloRotTutorial.patternsSeen(): Long = longGlobal("patternsSeen")

public fun HelloRotTutorial.lifetimeOrbs(): Long = longGlobal("lifetimeOrbs")

public fun HelloRotTutorial.activeSlot(): Long = longGlobal("activeSlot")
