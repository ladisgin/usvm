package org.usvm.openscad

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import org.usvm.approximation.RealInterval
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal data class StlPoint(val x: Double, val y: Double, val z: Double)

// Preserve the exact binary32 input coordinates and the outward-rounded
// binary64 bounds of the inverse image. None of these tests uses the file's
// stored normals, a distance tolerance or coordinates printed through CSG.
private class Column(box: VolumeAxes, private val axis: Int) {
    // Cyclic permutations keep the winding sign. A fresh column uses
    // the same local axes for the broad phase, the planes and both rays.
    private val u = (axis + 1) % 3
    private val v = (axis + 2) % 3
    private val local = listOf(box[u], box[v], box[axis])
    private val lo = local.map { BigDecimal(it.lower) }
    private val hi = local.map { BigDecimal(it.upper) }
    private var above = 0
    private var below = 0

    private fun StlPoint.coordinate(i: Int) = when (i) {
        0 -> x
        1 -> y
        else -> z
    }

    fun classify(faces: List<List<StlPoint>>, charge: () -> Unit): BoxRelation {
        val (x, y) = local
        for ((i, face) in faces.withIndex()) {
            if (i % 16 == 0) charge()
            if (face.all { it.coordinate(u) < x.lower } || face.all { it.coordinate(u) > x.upper } ||
                face.all { it.coordinate(v) < y.lower } || face.all { it.coordinate(v) > y.upper }) continue
            charge()
            if (!accept(face)) return BoxRelation.UNKNOWN
        }
        return relation()
    }

    // A triangle must miss the entire closed box, either in projection or
    // by strict separation from its plane. Otherwise the proof stops.
    private fun accept(face: List<StlPoint>): Boolean {
        val x = face.map { BigDecimal(it.coordinate(u)) }
        val y = face.map { BigDecimal(it.coordinate(v)) }
        val z = face.map { BigDecimal(it.coordinate(axis)) }
        val nz = (x[1] - x[0]) * (y[2] - y[0]) - (y[1] - y[0]) * (x[2] - x[0])
        val direction = nz.signum()
        var crosses = direction != 0
        if (crosses) for (i in 0..2) {
            val j = (i + 1) % 3
            val a = y[i] - y[j]
            val b = x[j] - x[i]
            fun side(px: BigDecimal, py: BigDecimal) = (a * (px - x[i]) + b * (py - y[i])).signum()
            val px = if (direction * a.signum() > 0) hi[0] else lo[0]
            val py = if (direction * b.signum() > 0) hi[1] else lo[1]
            if (direction * side(px, py) < 0) return true

            // Use the SAME generic vertical line for all faces. In case of
            // a tie evaluate the sign at (x + epsilon, y + epsilon^2) in
            // the limit from above. This counts a shared diagonal once.
            val sign = side(lo[0], lo[1]).takeIf { it != 0 } ?: a.signum().takeIf { it != 0 } ?: b.signum()
            if (direction * sign < 0) crosses = false
        }
        val nx = (y[1] - y[0]) * (z[2] - z[0]) - (z[1] - z[0]) * (y[2] - y[0])
        val ny = (z[1] - z[0]) * (x[2] - x[0]) - (x[1] - x[0]) * (z[2] - z[0])
        fun extremum(maximum: Boolean): Int {
            fun term(i: Int, n: BigDecimal, origin: BigDecimal): BigDecimal {
                val v = if ((n.signum() > 0) == maximum) hi[i] else lo[i]
                return n * (v - origin)
            }
            return (term(0, nx, x[0]) + term(1, ny, y[0]) + term(2, nz, z[0])).signum()
        }
        val side = when {
            extremum(false) > 0 -> 1
            extremum(true) < 0 -> -1
            else -> return false
        }
        if (crosses) {
            if (direction == side) below -= direction else above += direction
        }
        return true
    }

    // The box is connected and disjoint from the boundary. Both rays to
    // infinity must agree on its winding in the validated oriented shell.
    private fun relation() = when {
        above == 1 && below == 1 -> BoxRelation.INSIDE
        above == 0 && below == 0 -> BoxRelation.OUTSIDE
        else -> BoxRelation.UNKNOWN
    }
}

internal class IdealStl(
    private val faces: List<List<StlPoint>>, private val charge: () -> Unit, deferSweep: Boolean = false,
) {
    var computed = false
    var shellVerified = false
        private set

    init {
        // A structurally valid, closed mesh confines any material to its
        // vertex bounds. Establish simplicity before using its interior.
        if (deferSweep) validate(false) else verifyShell()
    }

    private fun validate(intersections: Boolean) {
        if (!validStlShell(faces, intersections, charge)) rejectVolume("unverified STL shell")
    }

    fun verifyShell() {
        if (shellVerified) return
        validate(true)
        shellVerified = true
    }

    private val vertices = faces.flatten()
    private fun span(f: (StlPoint) -> Double) = RealInterval(vertices.minOf(f), vertices.maxOf(f))
    val bounds = listOf(span { it.x }, span { it.y }, span { it.z })
    var columns = 0
        private set

    fun classify(box: VolumeAxes): BoxRelation {
        verifyShell()
        for (axis in 2 downTo 0) {
            columns++
            val relation = Column(box, axis).classify(faces, charge)
            if (!computed || relation != BoxRelation.UNKNOWN) return relation
        }
        return BoxRelation.UNKNOWN
    }

    // Only a search order. In particular a centroid projection can land
    // in a bore, or a cut higher in the tree may remove this entire layer.
    fun seeds(): Sequence<VolumeAxes> = sequence {
        verifyShell()
        val radius = bounds.minOf { it.upper - it.lower } / 256
        val mid = (bounds[2].lower + bounds[2].upper) / 2
        for (face in faces) {
            charge()
            if (face.any { it.z != bounds[2].upper }) continue
            val center = listOf(face.sumOf { it.x } / 3, face.sumOf { it.y } / 3, mid)
            if (center.all { it - radius < it && it < it + radius })
                yield(center.map { RealInterval(it - radius, it + radius) })
        }
    }
}

internal class IdealStlImports(private val assets: Map<String, ByteArray>, private val charge: () -> Unit) {
    private val meshes = mutableMapOf<String, IdealStl>()
    private var visits = 0

    fun read(node: BoundsNode, additive: Boolean = false): IdealStl {
        val args = geometryArguments(node.labels, node.values, listOf("file"),
            setOf("convexity", "\$fn", "\$fa", "\$fs"))
        val file = args["file"]
        val name = (file as? ComputedStl)?.file ?: file as? String ?: rejectVolume("missing STL file")
        val deferSweep = file is ComputedStl && additive && assets.size > 1
        val data = assets[name]?.takeIf { name.endsWith(".stl") && node.children.isEmpty() }
            ?: rejectVolume("expected an embedded STL in the 2021.01 profile")
        val mesh = meshes.getOrPut(name) {
            fun visit() {
                charge()
                visits++
            }
            val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
            if (data.size < 84) rejectVolume("truncated STL header")
            buffer.position(80)
            val count = buffer.int
            if (count !in 4..16384 || data.size != 84 + 50 * count)
                rejectVolume("expected a binary STL with 4 to 16384 facets and an exact length")
            fun coordinate(): Double {
                val value = buffer.float.toDouble()
                if (value !in -4096.0..4096.0) rejectVolume("invalid STL coordinate")
                return if (value == 0.0) 0.0 else value
            }
            val faces = List(count) {
                visit()
                repeat(3) { if (!buffer.float.isFinite()) rejectVolume("invalid STL normal") }
                val face = List(3) { StlPoint(coordinate(), coordinate(), coordinate()) }
                if (buffer.short.toInt() != 0) rejectVolume("unsupported STL attributes")
                face
            }
            IdealStl(faces, ::visit, deferSweep)
        }
        // A second occurrence can require a stronger proof than the first.
        if (!deferSweep) mesh.verifyShell()
        if (file is ComputedStl) mesh.computed = true
        return mesh
    }

    fun report(result: JsonObject) {
        if (meshes.isEmpty()) return
        result.addProperty("stlVisits", visits)
        result.add("stlAssets", JsonArray().apply {
            for ((file, mesh) in meshes) add(JsonObject().apply {
                addProperty("file", file)
                addProperty("triangles", (assets.getValue(file).size - 84) / 50)
                addProperty("columns", mesh.columns)
                if (mesh.computed) addProperty("shellVerified", mesh.shellVerified)
                add("min", JsonArray().apply { mesh.bounds.forEach { add(it.lower) } })
                add("max", JsonArray().apply { mesh.bounds.forEach { add(it.upper) } })
            })
        })
    }
}
