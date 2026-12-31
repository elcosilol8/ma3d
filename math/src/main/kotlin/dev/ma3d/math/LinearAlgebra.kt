package dev.ma3d.math

import kotlin.math.abs
import kotlin.math.sign
import kotlin.math.sqrt

/** Dense double vector of arbitrary dimension, immutable. */
public class VectorN(
    public val size: Int,
) {
    private val data: DoubleArray = DoubleArray(size)

    init {
        require(size > 0) { "VectorN size must be positive" }
    }

    public operator fun get(index: Int): Double {
        require(index in 0 until size) { "VectorN index $index out of 0..${size - 1}" }
        return data[index]
    }

    public fun toDoubleArray(): DoubleArray = data.copyOf()

    public operator fun plus(other: VectorN): VectorN {
        requireSameSize(other)
        return fromArray(DoubleArray(size) { data[it] + other.data[it] })
    }

    public operator fun minus(other: VectorN): VectorN {
        requireSameSize(other)
        return fromArray(DoubleArray(size) { data[it] - other.data[it] })
    }

    public operator fun times(scale: Double): VectorN = fromArray(DoubleArray(size) { data[it] * scale })

    public operator fun div(scale: Double): VectorN {
        require(scale != 0.0) { "VectorN division by zero" }
        return fromArray(DoubleArray(size) { data[it] / scale })
    }

    public operator fun unaryMinus(): VectorN = fromArray(DoubleArray(size) { -data[it] })

    public fun dot(other: VectorN): Double {
        requireSameSize(other)
        var sum = 0.0
        for (i in 0 until size) sum += data[i] * other.data[i]
        return sum
    }

    public fun normSquared(): Double = dot(this)

    public fun norm(): Double = sqrt(normSquared())

    public fun normL1(): Double {
        var sum = 0.0
        for (v in data) sum += abs(v)
        return sum
    }

    public fun normInf(): Double {
        var best = 0.0
        for (v in data) best = maxOf(best, abs(v))
        return best
    }

    public fun normalized(): VectorN {
        val n = norm()
        require(n > 0.0) { "Cannot normalize a zero VectorN" }
        return this / n
    }

    public fun distanceTo(other: VectorN): Double = (this - other).norm()

    public fun lerp(
        other: VectorN,
        t: Double,
    ): VectorN = this + (other - this) * t

    public fun componentMin(other: VectorN): VectorN {
        requireSameSize(other)
        return fromArray(DoubleArray(size) { minOf(data[it], other.data[it]) })
    }

    public fun componentMax(other: VectorN): VectorN {
        requireSameSize(other)
        return fromArray(DoubleArray(size) { maxOf(data[it], other.data[it]) })
    }

    public fun map(transform: (Double) -> Double): VectorN = fromArray(DoubleArray(size) { transform(data[it]) })

    public fun outerProduct(other: VectorN): Matrix =
        Matrix.ofRows(List(size) { r -> DoubleArray(other.size) { c -> data[r] * other.data[c] } })

    public fun isFinite(): Boolean = data.all { it.isFinite() }

    private fun requireSameSize(other: VectorN) {
        require(size == other.size) { "VectorN size mismatch: $size vs ${other.size}" }
    }

    override fun equals(other: Any?): Boolean = other is VectorN && size == other.size && data.contentEquals(other.data)

    override fun hashCode(): Int = 31 * size + data.contentHashCode()

    override fun toString(): String = data.joinToString(prefix = "VectorN[", postfix = "]")

    public companion object {
        public fun fromArray(values: DoubleArray): VectorN {
            require(values.isNotEmpty()) { "VectorN needs at least one value" }
            val v = VectorN(values.size)
            values.copyInto(v.data)
            return v
        }

        public fun of(vararg values: Double): VectorN = fromArray(values)

        public fun zeros(size: Int): VectorN = VectorN(size)

        public fun ones(size: Int): VectorN = fromArray(DoubleArray(size) { 1.0 })

        public fun basis(
            size: Int,
            index: Int,
        ): VectorN {
            require(index in 0 until size) { "basis index out of range" }
            val values = DoubleArray(size)
            values[index] = 1.0
            return fromArray(values)
        }

        public fun fromVec3(v: Vec3): VectorN = of(v.x.toDouble(), v.y.toDouble(), v.z.toDouble())
    }
}

/**
 * Dense row-major double matrix of arbitrary shape, immutable.
 * Factorizations (LU with partial pivoting, Householder QR, Cholesky,
 * symmetric Jacobi eigen, one-sided Jacobi SVD) are implemented here so
 * solvers never depend on an external linear-algebra library.
 */
public class Matrix private constructor(
    public val rows: Int,
    public val cols: Int,
    private val data: DoubleArray,
) {
    init {
        require(rows > 0 && cols > 0) { "Matrix dimensions must be positive" }
        require(data.size == rows * cols) { "Matrix data size mismatch" }
    }

    public operator fun get(
        row: Int,
        col: Int,
    ): Double {
        require(row in 0 until rows && col in 0 until cols) { "Matrix index ($row,$col) out of range" }
        return data[row * cols + col]
    }

    public fun toDoubleArray(): DoubleArray = data.copyOf()

    public fun row(index: Int): VectorN {
        require(index in 0 until rows) { "row index out of range" }
        return VectorN.fromArray(DoubleArray(cols) { data[index * cols + it] })
    }

    public fun column(index: Int): VectorN {
        require(index in 0 until cols) { "column index out of range" }
        return VectorN.fromArray(DoubleArray(rows) { data[it * cols + index] })
    }

    public operator fun plus(other: Matrix): Matrix {
        requireSameShape(other)
        return Matrix(rows, cols, DoubleArray(data.size) { data[it] + other.data[it] })
    }

    public operator fun minus(other: Matrix): Matrix {
        requireSameShape(other)
        return Matrix(rows, cols, DoubleArray(data.size) { data[it] - other.data[it] })
    }

    public operator fun times(scale: Double): Matrix = Matrix(rows, cols, DoubleArray(data.size) { data[it] * scale })

    public operator fun unaryMinus(): Matrix = Matrix(rows, cols, DoubleArray(data.size) { -data[it] })

    public operator fun times(other: Matrix): Matrix {
        require(cols == other.rows) { "Matrix multiply shape mismatch: ${rows}x$cols * ${other.rows}x${other.cols}" }
        val out = DoubleArray(rows * other.cols)
        for (r in 0 until rows) {
            for (k in 0 until cols) {
                val aik = data[r * cols + k]
                if (aik == 0.0) continue
                for (c in 0 until other.cols) {
                    out[r * other.cols + c] += aik * other.data[k * other.cols + c]
                }
            }
        }
        return Matrix(rows, other.cols, out)
    }

    public operator fun times(vector: VectorN): VectorN {
        require(cols == vector.size) { "Matrix-vector shape mismatch" }
        return VectorN.fromArray(
            DoubleArray(rows) { r ->
                var sum = 0.0
                for (c in 0 until cols) sum += data[r * cols + c] * vector[c]
                sum
            },
        )
    }

    public fun transpose(): Matrix {
        val out = DoubleArray(data.size)
        for (r in 0 until rows) for (c in 0 until cols) out[c * rows + r] = data[r * cols + c]
        return Matrix(cols, rows, out)
    }

    public fun trace(): Double {
        requireSquare("trace")
        var sum = 0.0
        for (i in 0 until rows) sum += data[i * cols + i]
        return sum
    }

    public fun frobeniusNorm(): Double {
        var sum = 0.0
        for (v in data) sum += v * v
        return sqrt(sum)
    }

    public fun normInf(): Double {
        var best = 0.0
        for (r in 0 until rows) {
            var rowSum = 0.0
            for (c in 0 until cols) rowSum += abs(data[r * cols + c])
            best = maxOf(best, rowSum)
        }
        return best
    }

    public fun norm1(): Double {
        var best = 0.0
        for (c in 0 until cols) {
            var colSum = 0.0
            for (r in 0 until rows) colSum += abs(data[r * cols + c])
            best = maxOf(best, colSum)
        }
        return best
    }

    public fun isSquare(): Boolean = rows == cols

    public fun isSymmetric(epsilon: Double = 1e-10): Boolean {
        if (!isSquare()) return false
        for (r in 0 until rows) {
            for (c in r + 1 until cols) {
                if (abs(data[r * cols + c] - data[c * cols + r]) > epsilon) return false
            }
        }
        return true
    }

    public fun isFinite(): Boolean = data.all { it.isFinite() }

    public fun submatrix(
        rowFrom: Int,
        rowToExclusive: Int,
        colFrom: Int,
        colToExclusive: Int,
    ): Matrix {
        require(rowFrom in 0 until rowToExclusive && rowToExclusive <= rows) { "bad row range" }
        require(colFrom in 0 until colToExclusive && colToExclusive <= cols) { "bad column range" }
        val outRows = rowToExclusive - rowFrom
        val outCols = colToExclusive - colFrom
        val out = DoubleArray(outRows * outCols)
        for (r in 0 until outRows) {
            for (c in 0 until outCols) {
                out[r * outCols + c] = data[(rowFrom + r) * cols + colFrom + c]
            }
        }
        return Matrix(outRows, outCols, out)
    }

    public fun withEntry(
        row: Int,
        col: Int,
        value: Double,
    ): Matrix {
        require(row in 0 until rows && col in 0 until cols) { "Matrix index out of range" }
        val copy = data.copyOf()
        copy[row * cols + col] = value
        return Matrix(rows, cols, copy)
    }

    /** LU factorization with partial pivoting. Throws on a (numerically) singular matrix. */
    public fun lu(): LuDecomposition {
        requireSquare("lu")
        val n = rows
        val a = data.copyOf()
        val perm = IntArray(n) { it }
        var sign = 1
        for (k in 0 until n) {
            var pivot = k
            var best = abs(a[k * n + k])
            for (i in k + 1 until n) {
                val candidate = abs(a[i * n + k])
                if (candidate > best) {
                    best = candidate
                    pivot = i
                }
            }
            require(best > 1e-14) { "Matrix is singular (zero pivot at step $k)" }
            if (pivot != k) {
                for (j in 0 until n) {
                    val tmp = a[k * n + j]
                    a[k * n + j] = a[pivot * n + j]
                    a[pivot * n + j] = tmp
                }
                val tmpP = perm[k]
                perm[k] = perm[pivot]
                perm[pivot] = tmpP
                sign = -sign
            }
            val pivotValue = a[k * n + k]
            for (i in k + 1 until n) {
                val factor = a[i * n + k] / pivotValue
                a[i * n + k] = factor
                for (j in k + 1 until n) {
                    a[i * n + j] -= factor * a[k * n + j]
                }
            }
        }
        return LuDecomposition(Matrix(n, n, a), perm, sign)
    }

    public fun determinant(): Double {
        requireSquare("determinant")
        return try {
            val lu = lu()
            var det = lu.permutationSign.toDouble()
            for (i in 0 until rows) det *= lu.combined[i, i]
            det
        } catch (e: IllegalArgumentException) {
            0.0
        }
    }

    public fun solve(rhs: VectorN): VectorN {
        requireSquare("solve")
        require(rhs.size == rows) { "rhs size mismatch" }
        return lu().solve(rhs)
    }

    public fun solve(rhs: Matrix): Matrix {
        requireSquare("solve")
        require(rhs.rows == rows) { "rhs row mismatch" }
        val lu = lu()
        val columns = List(rhs.cols) { lu.solve(rhs.column(it)) }
        return ofColumns(columns)
    }

    public fun inverse(): Matrix {
        requireSquare("inverse")
        return solve(identity(rows))
    }

    /** Householder QR. Q is rows x rows, R is rows x cols, A = Q * R. */
    public fun qr(): QrDecomposition {
        val m = rows
        val n = cols
        val r = data.copyOf()
        val q = DoubleArray(m * m) { if (it / m == it % m) 1.0 else 0.0 }
        val steps = minOf(m - 1, n)
        for (k in 0 until steps) {
            var normSq = 0.0
            for (i in k until m) normSq += r[i * n + k] * r[i * n + k]
            val norm = sqrt(normSq)
            if (norm < 1e-14) continue
            val alpha = if (r[k * n + k] >= 0.0) -norm else norm
            val v = DoubleArray(m)
            for (i in k until m) v[i] = r[i * n + k]
            v[k] -= alpha
            var vNormSq = 0.0
            for (i in k until m) vNormSq += v[i] * v[i]
            if (vNormSq < 1e-28) continue
            val beta = 2.0 / vNormSq
            for (j in k until n) {
                var dot = 0.0
                for (i in k until m) dot += v[i] * r[i * n + j]
                val factor = beta * dot
                for (i in k until m) r[i * n + j] -= factor * v[i]
            }
            for (i in 0 until m) {
                var dot = 0.0
                for (j in k until m) dot += q[i * m + j] * v[j]
                val factor = beta * dot
                for (j in k until m) q[i * m + j] -= factor * v[j]
            }
        }
        return QrDecomposition(Matrix(m, m, q), Matrix(m, n, r))
    }

    /** Least-squares solution of A x = b (overdetermined systems) via QR. */
    public fun leastSquares(rhs: VectorN): VectorN {
        require(rows >= cols) { "leastSquares needs rows >= cols" }
        require(rhs.size == rows) { "rhs size mismatch" }
        val qr = qr()
        val qtb = qr.q.transpose() * rhs
        val x = DoubleArray(cols)
        for (i in cols - 1 downTo 0) {
            var sum = qtb[i]
            for (j in i + 1 until cols) sum -= qr.r[i, j] * x[j]
            val diag = qr.r[i, i]
            require(abs(diag) > 1e-14) { "Matrix is rank deficient at column $i" }
            x[i] = sum / diag
        }
        return VectorN.fromArray(x)
    }

    /** Cholesky factor L (lower triangular) with A = L * L^T. Requires SPD input. */
    public fun cholesky(): Matrix {
        requireSquare("cholesky")
        val n = rows
        val l = DoubleArray(n * n)
        for (i in 0 until n) {
            for (j in 0..i) {
                var sum = data[i * n + j]
                for (k in 0 until j) sum -= l[i * n + k] * l[j * n + k]
                if (i == j) {
                    require(sum > 0.0) { "Matrix is not positive definite at index $i" }
                    l[i * n + j] = sqrt(sum)
                } else {
                    l[i * n + j] = sum / l[j * n + j]
                }
            }
        }
        return Matrix(n, n, l)
    }

    public fun isPositiveDefinite(): Boolean =
        try {
            cholesky()
            true
        } catch (e: IllegalArgumentException) {
            false
        }

    /**
     * Eigen-decomposition of a symmetric matrix by cyclic Jacobi rotations.
     * Eigenvalues are returned in descending order; columns of [EigenDecomposition.vectors]
     * are the matching unit eigenvectors.
     */
    public fun symmetricEigen(
        maxSweeps: Int = 100,
        tolerance: Double = 1e-12,
    ): EigenDecomposition {
        requireSquare("symmetricEigen")
        require(isSymmetric(1e-8)) { "symmetricEigen needs a symmetric matrix" }
        val n = rows
        val a = data.copyOf()
        val v = DoubleArray(n * n) { if (it / n == it % n) 1.0 else 0.0 }
        for (sweep in 0 until maxSweeps) {
            var off = 0.0
            for (p in 0 until n) {
                for (q in p + 1 until n) off += a[p * n + q] * a[p * n + q]
            }
            if (sqrt(off) < tolerance) break
            for (p in 0 until n - 1) {
                for (q in p + 1 until n) {
                    val apq = a[p * n + q]
                    if (abs(apq) < 1e-15) continue
                    val app = a[p * n + p]
                    val aqq = a[q * n + q]
                    val theta = 0.5 * (aqq - app) / apq
                    val t = (if (theta >= 0.0) 1.0 else -1.0) / (abs(theta) + sqrt(theta * theta + 1.0))
                    val c = 1.0 / sqrt(t * t + 1.0)
                    val s = t * c
                    for (k in 0 until n) {
                        val akp = a[k * n + p]
                        val akq = a[k * n + q]
                        a[k * n + p] = c * akp - s * akq
                        a[k * n + q] = s * akp + c * akq
                    }
                    for (k in 0 until n) {
                        val apk = a[p * n + k]
                        val aqk = a[q * n + k]
                        a[p * n + k] = c * apk - s * aqk
                        a[q * n + k] = s * apk + c * aqk
                    }
                    for (k in 0 until n) {
                        val vkp = v[k * n + p]
                        val vkq = v[k * n + q]
                        v[k * n + p] = c * vkp - s * vkq
                        v[k * n + q] = s * vkp + c * vkq
                    }
                }
            }
        }
        val values = DoubleArray(n) { a[it * n + it] }
        val order = (0 until n).sortedByDescending { values[it] }
        val sortedValues = DoubleArray(n) { values[order[it]] }
        val sortedVectors = DoubleArray(n * n)
        for (col in 0 until n) {
            for (r in 0 until n) sortedVectors[r * n + col] = v[r * n + order[col]]
        }
        return EigenDecomposition(VectorN.fromArray(sortedValues), Matrix(n, n, sortedVectors))
    }

    /**
     * Singular value decomposition by one-sided Jacobi rotations, for any shape.
     * Returns U (rows x k), singular values (descending), V (cols x k) with
     * k = min(rows, cols) and A = U * diag(s) * V^T.
     */
    public fun svd(
        maxSweeps: Int = 100,
        tolerance: Double = 1e-12,
    ): SvdDecomposition {
        val transposed = rows < cols
        val work = if (transposed) transpose() else this
        val m = work.rows
        val n = work.cols
        val a = work.data.copyOf()
        val v = DoubleArray(n * n) { if (it / n == it % n) 1.0 else 0.0 }
        for (sweep in 0 until maxSweeps) {
            var converged = true
            for (p in 0 until n - 1) {
                for (q in p + 1 until n) {
                    var alpha = 0.0
                    var beta = 0.0
                    var gamma = 0.0
                    for (i in 0 until m) {
                        val aip = a[i * n + p]
                        val aiq = a[i * n + q]
                        alpha += aip * aip
                        beta += aiq * aiq
                        gamma += aip * aiq
                    }
                    if (alpha == 0.0 || beta == 0.0) continue
                    if (abs(gamma) <= tolerance * sqrt(alpha * beta)) continue
                    converged = false
                    val zeta = (beta - alpha) / (2.0 * gamma)
                    val t = (if (zeta >= 0.0) 1.0 else -1.0) / (abs(zeta) + sqrt(1.0 + zeta * zeta))
                    val c = 1.0 / sqrt(1.0 + t * t)
                    val s = c * t
                    for (i in 0 until m) {
                        val aip = a[i * n + p]
                        val aiq = a[i * n + q]
                        a[i * n + p] = c * aip - s * aiq
                        a[i * n + q] = s * aip + c * aiq
                    }
                    for (i in 0 until n) {
                        val vip = v[i * n + p]
                        val viq = v[i * n + q]
                        v[i * n + p] = c * vip - s * viq
                        v[i * n + q] = s * vip + c * viq
                    }
                }
            }
            if (converged) break
        }
        val singular =
            DoubleArray(n) { col ->
                var sum = 0.0
                for (i in 0 until m) sum += a[i * n + col] * a[i * n + col]
                sqrt(sum)
            }
        val order = (0 until n).sortedByDescending { singular[it] }
        val sortedSingular = DoubleArray(n) { singular[order[it]] }
        val uData = DoubleArray(m * n)
        val vData = DoubleArray(n * n)
        for (col in 0 until n) {
            val source = order[col]
            val sigma = singular[source]
            for (i in 0 until m) {
                uData[i * n + col] = if (sigma > 0.0) a[i * n + source] / sigma else 0.0
            }
            for (i in 0 until n) vData[i * n + col] = v[i * n + source]
        }
        val u = Matrix(m, n, uData)
        val vMatrix = Matrix(n, n, vData)
        return if (transposed) {
            SvdDecomposition(vMatrix, VectorN.fromArray(sortedSingular), u)
        } else {
            SvdDecomposition(u, VectorN.fromArray(sortedSingular), vMatrix)
        }
    }

    /** Moore-Penrose pseudoinverse via SVD, truncating singular values below [tolerance]. */
    public fun pseudoinverse(tolerance: Double = 1e-10): Matrix {
        val svd = svd()
        val k = svd.singularValues.size
        val scaled = DoubleArray(svd.v.rows * k)
        for (r in 0 until svd.v.rows) {
            for (c in 0 until k) {
                val sigma = svd.singularValues[c]
                scaled[r * k + c] = if (sigma > tolerance) svd.v[r, c] / sigma else 0.0
            }
        }
        return Matrix(svd.v.rows, k, scaled) * svd.u.transpose()
    }

    public fun rank(tolerance: Double = 1e-10): Int {
        val svd = svd()
        var count = 0
        for (i in 0 until svd.singularValues.size) {
            if (svd.singularValues[i] > tolerance) count++
        }
        return count
    }

    public fun conditionNumber(): Double {
        val svd = svd()
        val max = svd.singularValues[0]
        val min = svd.singularValues[svd.singularValues.size - 1]
        return if (min == 0.0) Double.POSITIVE_INFINITY else max / min
    }

    /** Solves the normal equations with Tikhonov regularization lambda. */
    public fun ridgeRegression(
        rhs: VectorN,
        lambda: Double,
    ): VectorN {
        require(lambda >= 0.0) { "lambda must be >= 0" }
        require(rhs.size == rows) { "rhs size mismatch" }
        val ata = transpose() * this
        val regularized =
            Matrix(
                cols,
                cols,
                DoubleArray(cols * cols) { idx ->
                    ata.data[idx] + if (idx / cols == idx % cols) lambda else 0.0
                },
            )
        return regularized.solve(transpose() * rhs)
    }

    private fun requireSquare(op: String) {
        require(isSquare()) { "$op needs a square matrix, got ${rows}x$cols" }
    }

    private fun requireSameShape(other: Matrix) {
        require(rows == other.rows && cols == other.cols) { "Matrix shape mismatch" }
    }

    override fun equals(other: Any?): Boolean =
        other is Matrix && rows == other.rows && cols == other.cols && data.contentEquals(other.data)

    override fun hashCode(): Int = 31 * (31 * rows + cols) + data.contentHashCode()

    override fun toString(): String =
        (0 until rows).joinToString(prefix = "Matrix[", postfix = "]") { r ->
            (0 until cols).joinToString(prefix = "[", postfix = "]") { c -> this[r, c].toString() }
        }

    public companion object {
        public fun of(
            rows: Int,
            cols: Int,
            values: DoubleArray,
        ): Matrix {
            require(values.size == rows * cols) { "values size must be rows*cols" }
            return Matrix(rows, cols, values.copyOf())
        }

        public fun ofRows(rowValues: List<DoubleArray>): Matrix {
            require(rowValues.isNotEmpty() && rowValues[0].isNotEmpty()) { "Matrix needs rows and columns" }
            val cols = rowValues[0].size
            require(rowValues.all { it.size == cols }) { "all rows must have the same length" }
            val data = DoubleArray(rowValues.size * cols)
            rowValues.forEachIndexed { r, row -> row.copyInto(data, r * cols) }
            return Matrix(rowValues.size, cols, data)
        }

        public fun ofColumns(columns: List<VectorN>): Matrix {
            require(columns.isNotEmpty()) { "Matrix needs at least one column" }
            val rows = columns[0].size
            require(columns.all { it.size == rows }) { "all columns must have the same length" }
            val data = DoubleArray(rows * columns.size)
            columns.forEachIndexed { c, column ->
                for (r in 0 until rows) data[r * columns.size + c] = column[r]
            }
            return Matrix(rows, columns.size, data)
        }

        public fun zeros(
            rows: Int,
            cols: Int,
        ): Matrix = Matrix(rows, cols, DoubleArray(rows * cols))

        public fun ones(
            rows: Int,
            cols: Int,
        ): Matrix = Matrix(rows, cols, DoubleArray(rows * cols) { 1.0 })

        public fun identity(size: Int): Matrix = Matrix(size, size, DoubleArray(size * size) { if (it / size == it % size) 1.0 else 0.0 })

        public fun diagonal(values: DoubleArray): Matrix {
            require(values.isNotEmpty()) { "diagonal needs values" }
            val n = values.size
            return Matrix(n, n, DoubleArray(n * n) { if (it / n == it % n) values[it / n] else 0.0 })
        }

        public fun rotation2D(radians: Double): Matrix {
            val c = kotlin.math.cos(radians)
            val s = kotlin.math.sin(radians)
            return ofRows(listOf(doubleArrayOf(c, -s), doubleArrayOf(s, c)))
        }
    }
}

/** LU factors packed in one matrix: unit-lower L below the diagonal, U on/above it. */
public class LuDecomposition(
    public val combined: Matrix,
    public val permutation: IntArray,
    public val permutationSign: Int,
) {
    public fun solve(rhs: VectorN): VectorN {
        val n = combined.rows
        require(rhs.size == n) { "rhs size mismatch" }
        val y = DoubleArray(n) { rhs[permutation[it]] }
        for (i in 0 until n) {
            for (j in 0 until i) y[i] -= combined[i, j] * y[j]
        }
        val x = DoubleArray(n)
        for (i in n - 1 downTo 0) {
            var sum = y[i]
            for (j in i + 1 until n) sum -= combined[i, j] * x[j]
            x[i] = sum / combined[i, i]
        }
        return VectorN.fromArray(x)
    }

    public fun lower(): Matrix {
        val n = combined.rows
        return Matrix.of(
            n,
            n,
            DoubleArray(n * n) { idx ->
                val r = idx / n
                val c = idx % n
                when {
                    r == c -> 1.0
                    r > c -> combined[r, c]
                    else -> 0.0
                }
            },
        )
    }

    public fun upper(): Matrix {
        val n = combined.rows
        return Matrix.of(
            n,
            n,
            DoubleArray(n * n) { idx ->
                val r = idx / n
                val c = idx % n
                if (r <= c) combined[r, c] else 0.0
            },
        )
    }
}

public class QrDecomposition(
    public val q: Matrix,
    public val r: Matrix,
)

public class EigenDecomposition(
    public val values: VectorN,
    public val vectors: Matrix,
)

public class SvdDecomposition(
    public val u: Matrix,
    public val singularValues: VectorN,
    public val v: Matrix,
) {
    /** Reconstructs A = U * diag(s) * V^T. */
    public fun reconstruct(): Matrix {
        val k = singularValues.size
        val scaled =
            Matrix.of(
                u.rows,
                k,
                DoubleArray(u.rows * k) { idx ->
                    u[idx / k, idx % k] * singularValues[idx % k]
                },
            )
        return scaled * v.transpose()
    }
}

/** Iterative linear solvers for large sparse-ish systems given as matrix-vector products. */
public object IterativeSolvers {
    /** Conjugate gradient for symmetric positive definite operators. */
    public fun conjugateGradient(
        operator: (VectorN) -> VectorN,
        rhs: VectorN,
        tolerance: Double = 1e-10,
        maxIterations: Int = 1000,
    ): VectorN {
        var x = VectorN.zeros(rhs.size)
        var residual = rhs - operator(x)
        var direction = residual
        var rsOld = residual.dot(residual)
        val rhsNorm = maxOf(rhs.norm(), 1e-300)
        for (iteration in 0 until maxIterations) {
            if (sqrt(rsOld) / rhsNorm < tolerance) return x
            val ad = operator(direction)
            val denom = direction.dot(ad)
            require(abs(denom) > 1e-300) { "conjugate gradient broke down (not SPD?)" }
            val alpha = rsOld / denom
            x += direction * alpha
            residual -= ad * alpha
            val rsNew = residual.dot(residual)
            direction = residual + direction * (rsNew / rsOld)
            rsOld = rsNew
        }
        return x
    }

    /** Gauss-Seidel iterations on an explicit matrix. */
    public fun gaussSeidel(
        matrix: Matrix,
        rhs: VectorN,
        tolerance: Double = 1e-10,
        maxIterations: Int = 10000,
    ): VectorN {
        require(matrix.isSquare() && rhs.size == matrix.rows) { "gaussSeidel shape mismatch" }
        val n = matrix.rows
        val x = DoubleArray(n)
        for (iteration in 0 until maxIterations) {
            var maxDelta = 0.0
            for (i in 0 until n) {
                var sum = rhs[i]
                for (j in 0 until n) {
                    if (j != i) sum -= matrix[i, j] * x[j]
                }
                val diag = matrix[i, i]
                require(abs(diag) > 1e-14) { "gaussSeidel zero diagonal at $i" }
                val updated = sum / diag
                maxDelta = maxOf(maxDelta, abs(updated - x[i]))
                x[i] = updated
            }
            if (maxDelta < tolerance) break
        }
        return VectorN.fromArray(x)
    }

    /** Jacobi iterations on an explicit matrix. */
    public fun jacobi(
        matrix: Matrix,
        rhs: VectorN,
        tolerance: Double = 1e-10,
        maxIterations: Int = 10000,
    ): VectorN {
        require(matrix.isSquare() && rhs.size == matrix.rows) { "jacobi shape mismatch" }
        val n = matrix.rows
        var x = DoubleArray(n)
        for (iteration in 0 until maxIterations) {
            val next = DoubleArray(n)
            var maxDelta = 0.0
            for (i in 0 until n) {
                var sum = rhs[i]
                for (j in 0 until n) {
                    if (j != i) sum -= matrix[i, j] * x[j]
                }
                val diag = matrix[i, i]
                require(abs(diag) > 1e-14) { "jacobi zero diagonal at $i" }
                next[i] = sum / diag
                maxDelta = maxOf(maxDelta, abs(next[i] - x[i]))
            }
            x = next
            if (maxDelta < tolerance) break
        }
        return VectorN.fromArray(x)
    }

    /** Power iteration for the dominant eigenvector; returns value to vector. */
    public fun powerIteration(
        operator: (VectorN) -> VectorN,
        dimension: Int,
        tolerance: Double = 1e-12,
        maxIterations: Int = 10000,
    ): Pair<Double, VectorN> {
        var vector = VectorN.ones(dimension).normalized()
        var value = 0.0
        for (iteration in 0 until maxIterations) {
            val next = operator(vector)
            val norm = next.norm()
            require(norm > 0.0) { "power iteration hit the zero vector" }
            val normalized = next / norm
            val newValue = normalized.dot(operator(normalized))
            vector = normalized
            if (abs(newValue - value) < tolerance) {
                value = newValue
                break
            }
            value = newValue
        }
        return value to vector
    }
}
