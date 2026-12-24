package org.usvm.openscad

import org.usvm.approximation.RealInterval

/** Reflection is its own inverse. Enclose the matrix coefficients before
 * applying them so each coordinate of the input box occurs only once. */
internal fun idealVolumeMirror(node: BoundsNode, dim: Int, number: (Any?) -> RealInterval): VolumeMap {
    // OpenSCAD 2021.01 warns on both mirror() and mirror(undef). Neither
    // is evidence that a normal was explicitly provided by the program.
    val v = geometryArguments(node.labels, node.values, listOf("v"))["v"]
    if (v !is List<*> || v.size !in 2..3) rejectVolume("expected an explicit mirror normal")
    val zero = RealInterval(0.0, 0.0)
    val one = RealInterval(1.0, 1.0)
    val normal = if (v.size == 2) v.map(number) + zero else v.map(number)
    if (dim == 2 && normal[2] != zero) rejectVolume("expected planar mirror normal")
    val norm = normal.fold(zero) { acc, x -> acc + x * x }
    if (norm.lower <= 0) rejectVolume("possibly zero mirror normal")
    val factor = (one + one) / norm
    val matrix = List(dim) { i ->
        List(dim) { j -> (if (i == j) one else zero) - factor * normal[i] * normal[j] }
    }
    fun reflect(box: VolumeAxes) = matrix.map { row ->
        row.indices.fold(zero) { acc, i -> acc + row[i] * box[i] }
    }
    // A reflection normal to one planar axis merely changes its sign.
    // Oblique mirrors keep only the ordinary interval map.
    val axis = normal.indices.singleOrNull { normal[it].lower != 0.0 || normal[it].upper != 0.0 }
    if (dim == 2 && axis != null) {
        val scale = List(dim) { if (it == axis) -one else one }
        return VolumeMap(::reflect, ::reflect, prismInverse = { it.inverse(scale, List(dim) { zero }, null) })
    }
    return VolumeMap(::reflect, ::reflect,
        placeColumn = if (dim == 3 && axis != null && axis < 2) ({ it.reflect(axis) }) else null)
}
