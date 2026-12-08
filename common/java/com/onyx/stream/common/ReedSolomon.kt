package com.onyx.stream.common

/**
 * Systematic Reed-Solomon erasure code over GF(2^8) using a Cauchy matrix (same idea as the
 * RS FEC Sunshine/Moonlight use). k data shards + m parity shards; any k of the k+m shards
 * rebuild the data. Parity row j, data column i: coef = 1 / ((k + j) xor i).
 */
object ReedSolomon {
    private val EXP = IntArray(512)
    private val LOG = IntArray(256)
    /** MUL[a][b] = a*b in GF(256). */
    val MUL: Array<ByteArray>

    init {
        var x = 1
        for (i in 0 until 255) {
            EXP[i] = x; LOG[x] = i
            x = x shl 1
            if (x and 0x100 != 0) x = x xor 0x11D
        }
        for (i in 255 until 512) EXP[i] = EXP[i - 255]
        MUL = Array(256) { a -> ByteArray(256) { b -> mul(a, b).toByte() } }
    }

    fun mul(a: Int, b: Int): Int = if (a == 0 || b == 0) 0 else EXP[LOG[a] + LOG[b]]
    fun inv(a: Int): Int = EXP[255 - LOG[a]]
    fun coef(k: Int, j: Int, i: Int): Int = inv((k + j) xor i)

    /** data: k shards of equal length. Returns m parity shards. */
    fun encode(data: Array<ByteArray>, m: Int): Array<ByteArray> {
        val k = data.size
        val len = data[0].size
        return Array(m) { j ->
            val p = ByteArray(len)
            for (i in 0 until k) {
                val row = MUL[coef(k, j, i)]
                val d = data[i]
                for (b in 0 until len) p[b] = (p[b].toInt() xor row[d[b].toInt() and 0xFF].toInt()).toByte()
            }
            p
        }
    }

    /**
     * shards: size k+m, null = missing. Fills in missing data shards (indices < k) in place.
     * Returns false if there aren't enough shards.
     */
    fun decode(shards: Array<ByteArray?>, k: Int, m: Int, len: Int): Boolean {
        val missing = (0 until k).filter { shards[it] == null }
        if (missing.isEmpty()) return true
        val parity = (0 until m).filter { shards[k + it] != null }
        val e = missing.size
        if (parity.size < e) return false
        val use = parity.take(e)

        // RHS_r = parity_j - sum_{known i} c(j,i) * d_i
        val rhs = Array(e) { r -> shards[k + use[r]]!!.copyOf(len) }
        for (r in 0 until e) {
            val j = use[r]
            val out = rhs[r]
            for (i in 0 until k) {
                val d = shards[i] ?: continue
                val row = MUL[coef(k, j, i)]
                for (b in 0 until len) out[b] = (out[b].toInt() xor row[d[b].toInt() and 0xFF].toInt()).toByte()
            }
        }
        // Solve A x = rhs where A[r][c] = c(use[r], missing[c]) via Gauss-Jordan on A|I.
        val a = Array(e) { r -> IntArray(e) { c -> coef(k, use[r], missing[c]) } }
        val invA = Array(e) { r -> IntArray(e) { c -> if (r == c) 1 else 0 } }
        for (col in 0 until e) {
            var piv = col
            while (piv < e && a[piv][col] == 0) piv++
            if (piv == e) return false
            if (piv != col) {
                val t = a[piv]; a[piv] = a[col]; a[col] = t
                val u = invA[piv]; invA[piv] = invA[col]; invA[col] = u
            }
            val s = inv(a[col][col])
            for (c in 0 until e) { a[col][c] = mul(a[col][c], s); invA[col][c] = mul(invA[col][c], s) }
            for (r in 0 until e) {
                if (r == col || a[r][col] == 0) continue
                val f = a[r][col]
                for (c in 0 until e) {
                    a[r][c] = a[r][c] xor mul(f, a[col][c])
                    invA[r][c] = invA[r][c] xor mul(f, invA[col][c])
                }
            }
        }
        for (c in 0 until e) {
            val out = ByteArray(len)
            for (r in 0 until e) {
                val f = invA[c][r]
                if (f == 0) continue
                val row = MUL[f]
                val src = rhs[r]
                for (b in 0 until len) out[b] = (out[b].toInt() xor row[src[b].toInt() and 0xFF].toInt()).toByte()
            }
            shards[missing[c]] = out
        }
        return true
    }
}
