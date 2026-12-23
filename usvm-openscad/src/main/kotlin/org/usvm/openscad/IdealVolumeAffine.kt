package org.usvm.openscad

/** The fourth column is a translation. The caller checks the optional
 * homogeneous row and handles diagonal and triangular matrices directly. */
internal fun idealVolumeAffine(rows: List<VolumeAxes>): VolumeMap {
    fun dot(a: VolumeAxes, b: VolumeAxes) = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]

    // Cyclic row and column order incorporates each cofactor's sign.
    val cofactors = List(3) { i ->
        val a = rows[(i + 1) % 3]
        val b = rows[(i + 2) % 3]
        List(3) { j ->
            val u = (j + 1) % 3
            val v = (j + 2) % 3
            a[u] * b[v] - a[v] * b[u]
        }
    }
    val determinant = dot(rows[0], cofactors[0])
    if (determinant.lower <= 0 && determinant.upper >= 0) rejectVolume("possibly singular transform")
    // Transpose before dividing. All arithmetic, including the calculation
    // of the inverse for a constant matrix, uses outward intervals.
    val inverse = List(3) { i -> List(3) { j -> cofactors[j][i] / determinant } }
    return VolumeMap({ p ->
        List(3) { i -> dot(rows[i], p) + rows[i][3] }
    }, { p ->
        val relative = List(3) { i -> p[i] - rows[i][3] }
        inverse.map { dot(it, relative) }
    })
}
