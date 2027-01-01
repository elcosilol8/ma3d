package dev.ma3d.math

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Sparse linear algebra for physics constraints, cloth, fluids and navmesh
 * smoothing: CSR matrices plus the iterative solvers that scale past dense
 * factorisation. All solvers are deterministic — fixed iteration order, no
 * parallelism inside — so a constraint solve replays identically.
 */
public class SparseMatrixCsr(
    public val rows: Int,
    public val columns: Int,
    private val rowPointers: IntArray,
    private val columnIndices: IntArray,
    private val values: DoubleArray,
) {
    public val nonZeros: Int get() = values.size

    init {
        require(rows >= 1 && columns >= 1) { "dimensions must be positive" }
        require(rowPointers.size == rows + 1) { "rowPointers must have rows + 1 entries" }
        require(columnIndices.size == values.size) { "indices/values size mismatch" }
    }

    /** Entry lookup by binary search inside the row; 0.0 when absent. */
    public operator fun get(
        row: Int,
        column: Int,
    ): Double {
        require(row in 0 until rows && column in 0 until columns) { "index out of range" }
        var low = rowPointers[row]
        var high = rowPointers[row + 1] - 1
        while (low <= high) {
            val middle = (low + high) / 2
            when {
                columnIndices[middle] == column -> return values[middle]
                columnIndices[middle] < column -> low = middle + 1
                else -> high = middle - 1
            }
        }
        return 0.0
    }

    /** Sparse matrix-vector product y = A x. */
    public fun multiply(x: DoubleArray): DoubleArray {
        require(x.size == columns) { "vector size mismatch" }
        val out = DoubleArray(rows)
        for (row in 0 until rows) {
            var sum = 0.0
            for (index in rowPointers[row] until rowPointers[row + 1]) {
                sum += values[index] * x[columnIndices[index]]
            }
            out[row] = sum
        }
        return out
    }

    /** Transposed product y = A^T x without materialising the transpose. */
    public fun multiplyTranspose(x: DoubleArray): DoubleArray {
        require(x.size == rows) { "vector size mismatch" }
        val out = DoubleArray(columns)
        for (row in 0 until rows) {
            val scale = x[row]
            if (scale == 0.0) continue
            for (index in rowPointers[row] until rowPointers[row + 1]) {
                out[columnIndices[index]] += values[index] * scale
            }
        }
        return out
    }

    public fun diagonal(): DoubleArray {
        require(rows == columns) { "diagonal needs a square matrix" }
        return DoubleArray(rows) { this[it, it] }
    }

    /** Frobenius norm. */
    public fun frobeniusNorm(): Double {
        var sum = 0.0
        for (value in values) sum += value * value
        return sqrt(sum)
    }

    /** Dense expansion for debugging and small systems. */
    public fun toDense(): Array<DoubleArray> {
        val dense = Array(rows) { DoubleArray(columns) }
        for (row in 0 until rows) {
            for (index in rowPointers[row] until rowPointers[row + 1]) {
                dense[row][columnIndices[index]] += values[index]
            }
        }
        return dense
    }

    /** Transpose as a new CSR matrix. */
    public fun transpose(): SparseMatrixCsr {
        val counts = IntArray(columns)
        for (column in columnIndices) counts[column]++
        val pointers = IntArray(columns + 1)
        for (i in 0 until columns) pointers[i + 1] = pointers[i] + counts[i]
        val nextSlot = pointers.copyOf()
        val newColumns = IntArray(nonZeros)
        val newValues = DoubleArray(nonZeros)
        for (row in 0 until rows) {
            for (index in rowPointers[row] until rowPointers[row + 1]) {
                val slot = nextSlot[columnIndices[index]]++
                newColumns[slot] = row
                newValues[slot] = values[index]
            }
        }
        return SparseMatrixCsr(columns, rows, pointers, newColumns, newValues)
    }

    /** Builder collecting triplets; duplicate entries are summed. */
    public class Builder(
        private val rows: Int,
        private val columns: Int,
    ) {
        private val entries: MutableList<Triple<Int, Int, Double>> = mutableListOf()

        public fun add(
            row: Int,
            column: Int,
            value: Double,
        ): Builder {
            require(row in 0 until rows && column in 0 until columns) { "index out of range" }
            if (value != 0.0) entries.add(Triple(row, column, value))
            return this
        }

        public fun build(): SparseMatrixCsr {
            val sorted = entries.sortedWith(compareBy({ it.first }, { it.second }))
            val mergedColumns = ArrayList<Int>()
            val mergedValues = ArrayList<Double>()
            val pointers = IntArray(rows + 1)
            var cursor = 0
            for (row in 0 until rows) {
                pointers[row] = mergedValues.size
                while (cursor < sorted.size && sorted[cursor].first == row) {
                    val column = sorted[cursor].second
                    var sum = 0.0
                    while (cursor < sorted.size && sorted[cursor].first == row && sorted[cursor].second == column) {
                        sum += sorted[cursor].third
                        cursor++
                    }
                    if (sum != 0.0) {
                        mergedColumns.add(column)
                        mergedValues.add(sum)
                    }
                }
            }
            pointers[rows] = mergedValues.size
            return SparseMatrixCsr(
                rows,
                columns,
                pointers,
                mergedColumns.toIntArray(),
                mergedValues.toDoubleArray(),
            )
        }

        private fun List<Int>.toIntArray(): IntArray = IntArray(size) { this[it] }

        private fun List<Double>.toDoubleArray(): DoubleArray = DoubleArray(size) { this[it] }
    }

    public companion object {
        /** Builds CSR from a dense matrix, dropping exact zeros. */
        public fun fromDense(dense: Array<DoubleArray>): SparseMatrixCsr {
            require(dense.isNotEmpty() && dense[0].isNotEmpty()) { "dense matrix must not be empty" }
            val builder = Builder(dense.size, dense[0].size)
            for (row in dense.indices) {
                require(dense[row].size == dense[0].size) { "ragged dense matrix" }
                for (column in dense[row].indices) builder.add(row, column, dense[row][column])
            }
            return builder.build()
        }

        /** Identity matrix. */
        public fun identity(size: Int): SparseMatrixCsr {
            val builder = Builder(size, size)
            for (i in 0 until size) builder.add(i, i, 1.0)
            return builder.build()
        }

        /**
         * 2D Poisson Laplacian on a [width] x [height] grid (5-point stencil),
         * the canonical test problem for iterative solvers and a building
         * block for fluid pressure projection.
         */
        public fun poisson2d(
            width: Int,
            height: Int,
        ): SparseMatrixCsr {
            require(width >= 1 && height >= 1) { "grid dimensions must be positive" }
            val builder = Builder(width * height, width * height)
            for (y in 0 until height) {
                for (x in 0 until width) {
                    val index = y * width + x
                    builder.add(index, index, 4.0)
                    if (x > 0) builder.add(index, index - 1, -1.0)
                    if (x + 1 < width) builder.add(index, index + 1, -1.0)
                    if (y > 0) builder.add(index, index - width, -1.0)
                    if (y + 1 < height) builder.add(index, index + width, -1.0)
                }
            }
            return builder.build()
        }
    }
}

/** Result of an iterative solve. */
public data class IterativeSolveResult(
    public val solution: DoubleArray,
    public val iterations: Int,
    public val residualNorm: Double,
    public val converged: Boolean,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is IterativeSolveResult) return false
        return solution.contentEquals(other.solution) &&
            iterations == other.iterations &&
            residualNorm == other.residualNorm &&
            converged == other.converged
    }

    override fun hashCode(): Int {
        var result = solution.contentHashCode()
        result = 31 * result + iterations
        result = 31 * result + residualNorm.hashCode()
        result = 31 * result + converged.hashCode()
        return result
    }
}

/** Iterative solvers for sparse systems A x = b. */
public object SparseSolvers {
    private fun norm(vector: DoubleArray): Double {
        var sum = 0.0
        for (value in vector) sum += value * value
        return sqrt(sum)
    }

    private fun dot(
        a: DoubleArray,
        b: DoubleArray,
    ): Double {
        var sum = 0.0
        for (i in a.indices) sum += a[i] * b[i]
        return sum
    }

    private fun residual(
        matrix: SparseMatrixCsr,
        x: DoubleArray,
        b: DoubleArray,
    ): DoubleArray {
        val ax = matrix.multiply(x)
        return DoubleArray(b.size) { b[it] - ax[it] }
    }

    /**
     * Jacobi iteration. Slow but embarrassingly parallel in structure and a
     * fine smoother inside multigrid; deterministic here by construction.
     */
    public fun jacobi(
        matrix: SparseMatrixCsr,
        b: DoubleArray,
        initialGuess: DoubleArray = DoubleArray(b.size),
        tolerance: Double = 1e-10,
        maxIterations: Int = 10_000,
    ): IterativeSolveResult {
        val diagonal = matrix.diagonal()
        require(diagonal.all { it != 0.0 }) { "zero diagonal entry" }
        var x = initialGuess.copyOf()
        val bNorm = maxOf(norm(b), 1e-300)
        var iterations = 0
        while (iterations < maxIterations) {
            val ax = matrix.multiply(x)
            val next = DoubleArray(b.size) { x[it] + (b[it] - ax[it]) / diagonal[it] }
            x = next
            iterations++
            val residualNorm = norm(residual(matrix, x, b)) / bNorm
            if (residualNorm < tolerance) return IterativeSolveResult(x, iterations, residualNorm, true)
        }
        return IterativeSolveResult(x, iterations, norm(residual(matrix, x, b)) / bNorm, false)
    }

    /** Gauss-Seidel with successive over-relaxation factor [omega] in (0, 2). */
    public fun gaussSeidelSor(
        matrix: SparseMatrixCsr,
        b: DoubleArray,
        omega: Double = 1.0,
        initialGuess: DoubleArray = DoubleArray(b.size),
        tolerance: Double = 1e-10,
        maxIterations: Int = 10_000,
    ): IterativeSolveResult {
        require(omega > 0.0 && omega < 2.0) { "omega must lie in (0, 2)" }
        val x = initialGuess.copyOf()
        val bNorm = maxOf(norm(b), 1e-300)
        var iterations = 0
        while (iterations < maxIterations) {
            for (row in 0 until matrix.rows) {
                var sum = b[row]
                var diagonal = 0.0
                for (column in 0 until matrix.columns) {
                    val value = matrix[row, column]
                    if (column == row) diagonal = value else sum -= value * x[column]
                }
                require(diagonal != 0.0) { "zero diagonal entry at row $row" }
                x[row] = (1.0 - omega) * x[row] + omega * sum / diagonal
            }
            iterations++
            val residualNorm = norm(residual(matrix, x, b)) / bNorm
            if (residualNorm < tolerance) return IterativeSolveResult(x, iterations, residualNorm, true)
        }
        return IterativeSolveResult(x, iterations, norm(residual(matrix, x, b)) / bNorm, false)
    }

    /**
     * Conjugate gradient for symmetric positive-definite systems, with
     * optional Jacobi preconditioning. The workhorse for cloth and soft-body
     * constraint projection.
     */
    public fun conjugateGradient(
        matrix: SparseMatrixCsr,
        b: DoubleArray,
        initialGuess: DoubleArray = DoubleArray(b.size),
        tolerance: Double = 1e-12,
        maxIterations: Int = 10_000,
        precondition: Boolean = true,
    ): IterativeSolveResult {
        val x = initialGuess.copyOf()
        var r = residual(matrix, x, b)
        val inverseDiagonal =
            if (precondition) {
                val diagonal = matrix.diagonal()
                DoubleArray(b.size) { if (diagonal[it] != 0.0) 1.0 / diagonal[it] else 1.0 }
            } else {
                DoubleArray(b.size) { 1.0 }
            }
        var z = DoubleArray(b.size) { r[it] * inverseDiagonal[it] }
        var p = z.copyOf()
        var rz = dot(r, z)
        val bNorm = maxOf(norm(b), 1e-300)
        var iterations = 0
        while (iterations < maxIterations) {
            if (norm(r) / bNorm < tolerance) break
            val ap = matrix.multiply(p)
            val pAp = dot(p, ap)
            require(pAp > 0.0) { "matrix is not positive definite along search direction" }
            val alpha = rz / pAp
            for (i in x.indices) {
                x[i] += alpha * p[i]
                r[i] -= alpha * ap[i]
            }
            iterations++
            z = DoubleArray(b.size) { r[it] * inverseDiagonal[it] }
            val rzNext = dot(r, z)
            val beta = rzNext / rz
            for (i in p.indices) p[i] = z[i] + beta * p[i]
            rz = rzNext
        }
        val residualNorm = norm(residual(matrix, x, b)) / bNorm
        return IterativeSolveResult(x, iterations, residualNorm, residualNorm < tolerance)
    }

    /** BiCGSTAB for general (non-symmetric) sparse systems. */
    public fun bicgstab(
        matrix: SparseMatrixCsr,
        b: DoubleArray,
        initialGuess: DoubleArray = DoubleArray(b.size),
        tolerance: Double = 1e-12,
        maxIterations: Int = 10_000,
    ): IterativeSolveResult {
        val x = initialGuess.copyOf()
        var r = residual(matrix, x, b)
        val rHat = r.copyOf()
        val bNorm = maxOf(norm(b), 1e-300)
        var rho = 1.0
        var alpha = 1.0
        var omega = 1.0
        var v = DoubleArray(b.size)
        var p = DoubleArray(b.size)
        var iterations = 0
        while (iterations < maxIterations) {
            if (norm(r) / bNorm < tolerance) break
            val rhoNext = dot(rHat, r)
            if (abs(rhoNext) < 1e-300) break
            val beta = (rhoNext / rho) * (alpha / omega)
            for (i in p.indices) p[i] = r[i] + beta * (p[i] - omega * v[i])
            v = matrix.multiply(p)
            val rHatV = dot(rHat, v)
            if (abs(rHatV) < 1e-300) break
            alpha = rhoNext / rHatV
            val s = DoubleArray(b.size) { r[it] - alpha * v[it] }
            if (norm(s) / bNorm < tolerance) {
                for (i in x.indices) x[i] += alpha * p[i]
                r = s
                iterations++
                break
            }
            val t = matrix.multiply(s)
            val tt = dot(t, t)
            if (tt < 1e-300) break
            omega = dot(t, s) / tt
            for (i in x.indices) x[i] += alpha * p[i] + omega * s[i]
            r = DoubleArray(b.size) { s[it] - omega * t[it] }
            rho = rhoNext
            iterations++
            if (abs(omega) < 1e-300) break
        }
        val residualNorm = norm(residual(matrix, x, b)) / bNorm
        return IterativeSolveResult(x, iterations, residualNorm, residualNorm < tolerance)
    }

    /**
     * Restarted GMRES([restart]) with modified Gram-Schmidt Arnoldi and Givens
     * rotations. Robust for the non-symmetric systems advection produces.
     */
    public fun gmres(
        matrix: SparseMatrixCsr,
        b: DoubleArray,
        restart: Int = 30,
        initialGuess: DoubleArray = DoubleArray(b.size),
        tolerance: Double = 1e-12,
        maxRestarts: Int = 100,
    ): IterativeSolveResult {
        require(restart >= 1) { "restart must be positive" }
        val x = initialGuess.copyOf()
        val bNorm = maxOf(norm(b), 1e-300)
        var totalIterations = 0
        repeat(maxRestarts) {
            val r = residual(matrix, x, b)
            val beta = norm(r)
            if (beta / bNorm < tolerance) {
                return IterativeSolveResult(x, totalIterations, beta / bNorm, true)
            }
            val basis = Array(restart + 1) { DoubleArray(b.size) }
            for (i in r.indices) basis[0][i] = r[i] / beta
            val hessenberg = Array(restart + 1) { DoubleArray(restart) }
            val cosines = DoubleArray(restart)
            val sines = DoubleArray(restart)
            val g = DoubleArray(restart + 1)
            g[0] = beta
            var innerSteps = 0
            for (j in 0 until restart) {
                var w = matrix.multiply(basis[j])
                for (i in 0..j) {
                    hessenberg[i][j] = dot(w, basis[i])
                    for (k in w.indices) w[k] -= hessenberg[i][j] * basis[i][k]
                }
                hessenberg[j + 1][j] = norm(w)
                if (hessenberg[j + 1][j] > 0.0) {
                    for (k in w.indices) basis[j + 1][k] = w[k] / hessenberg[j + 1][j]
                }
                for (i in 0 until j) {
                    val temp = cosines[i] * hessenberg[i][j] + sines[i] * hessenberg[i + 1][j]
                    hessenberg[i + 1][j] = -sines[i] * hessenberg[i][j] + cosines[i] * hessenberg[i + 1][j]
                    hessenberg[i][j] = temp
                }
                val denominator = sqrt(hessenberg[j][j] * hessenberg[j][j] + hessenberg[j + 1][j] * hessenberg[j + 1][j])
                if (denominator == 0.0) {
                    innerSteps = j + 1
                    break
                }
                cosines[j] = hessenberg[j][j] / denominator
                sines[j] = hessenberg[j + 1][j] / denominator
                hessenberg[j][j] = cosines[j] * hessenberg[j][j] + sines[j] * hessenberg[j + 1][j]
                hessenberg[j + 1][j] = 0.0
                val gTemp = cosines[j] * g[j]
                g[j + 1] = -sines[j] * g[j]
                g[j] = gTemp
                innerSteps = j + 1
                totalIterations++
                if (abs(g[j + 1]) / bNorm < tolerance) break
            }
            val y = DoubleArray(innerSteps)
            for (row in innerSteps - 1 downTo 0) {
                var sum = g[row]
                for (column in row + 1 until innerSteps) sum -= hessenberg[row][column] * y[column]
                y[row] = if (hessenberg[row][row] != 0.0) sum / hessenberg[row][row] else 0.0
            }
            for (j in 0 until innerSteps) {
                for (i in x.indices) x[i] += y[j] * basis[j][i]
            }
        }
        val residualNorm = norm(residual(matrix, x, b)) / bNorm
        return IterativeSolveResult(x, totalIterations, residualNorm, residualNorm < tolerance)
    }

    /**
     * Dominant eigenpair by power iteration with Rayleigh quotient; used for
     * spectral analysis of propagation and diffusion operators.
     */
    public fun dominantEigenpair(
        matrix: SparseMatrixCsr,
        tolerance: Double = 1e-12,
        maxIterations: Int = 10_000,
    ): Pair<Double, DoubleArray> {
        require(matrix.rows == matrix.columns) { "eigenpair needs a square matrix" }
        var vector = DoubleArray(matrix.rows) { 1.0 }
        val initialNorm = norm(vector)
        for (i in vector.indices) vector[i] /= initialNorm
        var eigenvalue = 0.0
        repeat(maxIterations) {
            val product = matrix.multiply(vector)
            val productNorm = norm(product)
            require(productNorm > 0.0) { "zero matrix has no dominant eigenpair" }
            val next = DoubleArray(product.size) { product[it] / productNorm }
            val rayleigh = dot(next, matrix.multiply(next))
            var change = 0.0
            for (i in next.indices) change = maxOf(change, abs(next[i] - vector[i]))
            vector = next
            eigenvalue = rayleigh
            if (change < tolerance) return eigenvalue to vector
        }
        return eigenvalue to vector
    }
}
