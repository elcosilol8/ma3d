package dev.ma3d.bench

/**
 * Bench entry point: runs the standard engine suite and prints a readable
 * report. Usage: `bench [scale] [iterations] [--csv|--markdown]`.
 * Checksums are reproducible across machines; timings are not, and are
 * labeled as measured on this machine.
 */
public fun runBenchSuite(
    scale: Int = 1,
    iterations: Int = 25,
): BenchSuiteReport {
    require(scale > 0) { "scale must be positive" }
    require(iterations > 0) { "iterations must be positive" }
    val runner = BenchSuiteRunner(warmupIterations = 5, iterations = iterations)
    return runner.run("ma3d engine microbenchmarks (scale=$scale)", EngineBenchSuites.standard(scale))
}

public fun main(args: Array<String>) {
    val scale = args.firstOrNull { it.toIntOrNull() != null }?.toIntOrNull() ?: 1
    val iterations = args.filter { it.toIntOrNull() != null }.getOrNull(1)?.toIntOrNull() ?: 25
    val report = runBenchSuite(scale, iterations)
    when {
        "--csv" in args -> print(report.toCsv())
        "--markdown" in args -> print(report.toMarkdown())
        else -> {
            println(report.toText())
            println("(timings measured on this machine; checksums are reproducible)")
        }
    }
}
