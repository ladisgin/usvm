package org.usvm.openscad

import java.math.BigInteger
import java.util.ArrayDeque

internal class DiagramBudgetExceeded(message: String) : RuntimeException(message)

/**
 * Reduced ordered multi-valued decision diagrams over finite input domains. A branch at
 * axis i has one edge per input choice; children depend only on axes greater than i.
 * Identical subgraphs have one handle and a branch with identical children disappears.
 * Terminals may hold any immutable machine value. Path predicates have Boolean leaves.
 */
internal class DecisionDiagrams(
    domainSizes: List<Int>,
    private val maxNodes: Int,
    private val axisOrder: IntArray? = null,
) {
    // Levels are internal. Variables and returned choice indices always use input order.
    private val sizes = axisOrder?.map { domainSizes[it] } ?: domainSizes.toList()
    private val levels = axisOrder?.let { order ->
        IntArray(order.size).also { inverse -> order.forEachIndexed { level, input -> inverse[input] = level } }
    }
    private val singleton = sizes.all { it == 1 }
    private sealed interface Node
    private class Leaf(val value: Any?, val hash: Int, var previous: Int = -1) : Node
    private data class Branch(val axis: Int, val children: List<Int>) : Node

    private val nodes = mutableListOf<Node>()
    // A numeric handle may be recycled by releaseFrame. A memoized call
    // can compare identities without retaining leaves or their payloads.
    private val identities = java.util.WeakHashMap<Leaf, Any>()
    fun leafIdentity(handle: Int): Any = identities.getOrPut(nodes[handle] as Leaf) { Any() }

    private val branches = HashMap<Branch, Int>()
    // Each bucket is a stack of leaf handles in allocation order. Rewinding
    // a frame pops its entries without re-hashing potentially large vectors.
    private var buckets = IntArray(16) { -1 }
    private var yes = -1
    private var no = -1
    private var undef = -1
    val nodeCount: Int get() = nodes.size
    var peakNodeCount = 0
        private set
    var reclaimedNodes = 0L
        private set

    // The caller has ruled out any escaping frame-local handles except result.
    fun releaseFrame(mark: Int, result: Int): Int {
        if (nodeCount - mark < 8) return result
        // Older nodes cannot point into this frame. Keep the common leaf case
        // allocation-free for scalars, including singleton execution.
        val root = nodes[result]
        val saved = when {
            result < mark -> null
            root is Leaf -> {
                if (inspect(root.value, 65536) < 0) return result
                null
            }
            else -> saveResult(mark, result) ?: return result
        }
        val previous = nodeCount
        while (nodeCount > mark) {
            val handle = nodes.lastIndex
            when (val removed = nodes.removeAt(handle)) {
                is Leaf -> {
                    val slot = removed.hash and buckets.lastIndex
                    check(buckets[slot] == handle)
                    buckets[slot] = removed.previous
                }
                is Branch -> check(branches.remove(removed) == handle)
            }
            if (counts.isNotEmpty()) counts.remove(handle)
        }
        if (yes >= mark) yes = -1
        if (no >= mark) no = -1
        if (undef >= mark) undef = -1
        val restored = when {
            result < mark -> result
            root is Leaf -> constant(root.value)
            else -> {
                // Handles are topological. Restore children before parents,
                // retaining shared subgraphs and respecting the internal axis order.
                val handles = HashMap<Int, Int>()
                for ((old, node) in checkNotNull(saved)) {
                    handles[old] = when (node) {
                        is Leaf -> constant(node.value)
                        is Branch -> branch(node.axis, node.children.map { if (it < mark) it else handles.getValue(it) })
                    }
                }
                handles.getValue(result)
            }
        }
        reclaimedNodes += previous - nodeCount
        return restored
    }

    // Validate the whole reachable suffix before changing any table. A new
    // closure, even inside a list, can retain arbitrary handles in its bindings.
    private fun saveResult(mark: Int, result: Int): Map<Int, Node>? {
        val saved = sortedMapOf(result to nodes[result])
        val pending = ArrayDeque<Int>()
        pending.addLast(result)
        var remaining = 65536
        while (pending.isNotEmpty()) {
            when (val node = nodes[pending.removeLast()]) {
                is Leaf -> {
                    remaining = inspect(node.value, remaining)
                    if (remaining < 0) return null
                }
                is Branch -> {
                    remaining -= node.children.size
                    if (remaining < 0) return null
                    for (child in node.children) {
                        if (child >= mark && saved.putIfAbsent(child, nodes[child]) == null) pending.addLast(child)
                    }
                }
            }
        }
        return saved
    }

    // Bound work across all edges and nested list elements, even on shared
    // sublists with exponential expansion. Negative means keep the frame.
    private fun inspect(value: Any?, budget: Int): Int {
        if (value !is List<*>) return if (scalar(value)) budget else -1
        var remaining = budget
        val pending = ArrayDeque<List<*>>()
        pending.addLast(value)
        while (pending.isNotEmpty()) {
            val list = pending.removeLast()
            if (list.size > remaining) return -1
            remaining -= list.size
            for (element in list) {
                if (element is List<*>) pending.addLast(element)
                else if (!scalar(element)) return -1
            }
        }
        return remaining
    }

    private fun scalar(value: Any?) = value == null || value is Double || value is Boolean || value is String

    init {
        require(sizes.all { it > 0 }) { "A decision-diagram axis needs at least one choice" }
        require(maxNodes > 0) { "maxNodes must be positive" }
    }

    private fun append(node: Node): Int {
        if (nodeCount >= maxNodes) throw DiagramBudgetExceeded("Decision diagram exceeds $maxNodes nodes")
        nodes.add(node)
        peakNodeCount = maxOf(peakNodeCount, nodeCount)
        return nodes.lastIndex
    }

    private fun link(handle: Int, leaf: Leaf) {
        val slot = leaf.hash and buckets.lastIndex
        leaf.previous = buckets[slot]
        buckets[slot] = handle
    }

    fun constant(value: Any?): Int {
        // Lazy creation preserves the original node budget and handle order.
        if (value is Boolean) {
            val handle = if (value) yes else no
            if (handle >= 0) return handle
        } else if (value == null && undef >= 0) return undef

        val raw = value.hashCode()
        val hash = raw xor (raw ushr 16)
        var handle = buckets[hash and buckets.lastIndex]
        while (handle >= 0) {
            val leaf = nodes[handle] as Leaf
            // Boxed equality distinguishes signed zeros and preserves identity
            // for closures and objects, including inside aggregate values.
            if (hash == leaf.hash && value == leaf.value) return handle
            handle = leaf.previous
        }
        val added = Leaf(value, hash)
        handle = append(added)
        if (handle >= buckets.size && buckets.size < (1 shl 30)) {
            buckets = IntArray(buckets.size * 2) { -1 }
            for (i in 0 until handle) (nodes[i] as? Leaf)?.let { link(i, it) }
        }
        link(handle, added)
        if (value is Boolean) {
            if (value) yes = handle else no = handle
        } else if (value == null) undef = handle
        return handle
    }

    private fun branch(axis: Int, edges: List<Int>): Int {
        val first = edges.first()
        if (edges.all { it == first }) return first
        val node = Branch(axis, edges)
        return branches.getOrPut(node) { append(node) }
    }

    fun variable(axis: Int, choices: List<Any?>): Int {
        val level = levels?.get(axis) ?: axis
        require(level in sizes.indices && choices.size == sizes[level]) { "Wrong choices for axis $axis" }
        return branch(level, choices.map(::constant))
    }

    /** Complement of one input tuple. A mismatching choice already admits every
     * suffix. Read the input leaves directly so equal choices share a rejection
     * and boxed binary64 values retain their sign of zero, even in vectors. */
    fun outsideTuple(variables: List<Int>, tuple: List<Any?>): Int {
        val allow = constant(true)
        var suffix = constant(false)
        for (level in sizes.indices.reversed()) {
            val axis = axisOrder?.get(level) ?: level
            val variable = nodes[variables[axis]]
            suffix = branch(level, List(sizes[level]) { choice ->
                val leaf = if (variable is Branch) nodes[variable.children[choice]] else variable
                if ((leaf as Leaf).value == tuple[axis]) suffix else allow
            })
            if (suffix == allow) break
        }
        return suffix
    }

    /** Invoke the primitive only on reachable terminal tuples. Outside the path its value is undef. */
    fun lift(path: Int, args: List<Int>, op: (List<Any?>) -> Any?): Int =
        applyOn(path, args, outside = null, op = op)

    fun truth(path: Int, value: Int): Int {
        val node = nodes[value]
        if (node is Leaf) return if (ValueOperations.truth(node.value)) path else constant(false)
        return applyOn(path, listOf(value), outside = false) { ValueOperations.truth(it.single()) }
    }

    fun and(left: Int, right: Int): Int = if (left == right) left else truth(left, right)

    /** Union of Boolean path guards, including overlapping sets of models. */
    fun or(left: Int, right: Int): Int {
        if (left == right) return left
        val all = constant(true)
        if (left == all || right == all) return all
        return applyOn(all, listOf(left, right), outside = false) { it[0] == true || it[1] == true }
    }

    fun negate(path: Int): Int =
        applyOn(constant(true), listOf(path), outside = false) { !ValueOperations.truth(it.single()) }

    private data class Frame(
        val tuple: List<Int>,
        val axis: Int,
        val results: MutableList<Int> = mutableListOf(),
    )

    /** Apply with a local computed table. Each distinct tuple of cofactors is visited once.
     * Both traversals use explicit stacks so the number of symbolic inputs does not bound
     * the JVM call stack. The first component is a Boolean guard, including at terminals.
     */
    private fun applyOn(path: Int, args: List<Int>, outside: Any?, op: (List<Any?>) -> Any?): Int {
        // Terminal tuples need no traversal stack or memo table.
        val guardNode = nodes[path]
        if (guardNode is Leaf) {
            if (!ValueOperations.truth(guardNode.value)) return constant(outside)
            if (singleton || args.all { nodes[it] is Leaf }) {
                val values = when (args.size) {
                    0 -> emptyList()
                    1 -> listOf((nodes[args[0]] as Leaf).value)
                    else -> args.map { (nodes[it] as Leaf).value }
                }
                return constant(op(values))
            }
        }
        val memo = HashMap<List<Int>, Int>()
        val frames = ArrayDeque<Frame>()
        var tuple = listOf(path) + args
        while (true) {
            var result = memo[tuple]
            if (result == null) {
                if (memo.size.toLong() + frames.size >= maxNodes) {
                    throw DiagramBudgetExceeded("Decision diagram operation exceeds $maxNodes distinct subproblems")
                }
                val guard = nodes[tuple.first()]
                if (guard is Leaf && !ValueOperations.truth(guard.value)) {
                    result = constant(outside)
                } else {
                    val axis = tuple.minOf { (nodes[it] as? Branch)?.axis ?: sizes.size }
                    if (axis == sizes.size) {
                        val values = args.indices.map { (nodes[tuple[it + 1]] as Leaf).value }
                        result = constant(op(values))
                    } else {
                        frames.addLast(Frame(tuple, axis))
                    }
                }
                if (result != null) memo[tuple] = result
            }
            while (result != null) {
                if (frames.isEmpty()) return result
                val parent = frames.last
                parent.results.add(result)
                if (parent.results.size < sizes[parent.axis]) break
                frames.removeLast()
                result = branch(parent.axis, parent.results)
                memo[parent.tuple] = result
            }
            val frame = frames.last
            val choice = frame.results.size
            tuple = frame.tuple.map { handle ->
                val node = nodes[handle]
                if (node is Branch && node.axis == frame.axis) node.children[choice] else handle
            }
        }
    }

    fun evaluate(node: Int, model: IntArray): Any? {
        require(model.size == sizes.size)
        var current = nodes[node]
        while (current is Branch) {
            val input = axisOrder?.get(current.axis) ?: current.axis
            current = nodes[current.children[model[input]]]
        }
        return (current as Leaf).value
    }

    /** Visit the input choices allowed by a Boolean guard, including reduced (skipped) axes. */
    fun forEachModel(path: Int, visit: (IntArray) -> Unit) {
        check(axisOrder == null) { "Ordered echo enumeration requires the original input order" }
        val model = IntArray(sizes.size)
        val guards = IntArray(sizes.size + 1)
        guards[0] = path
        val no = constant(false)
        var axis = 0
        while (axis >= 0) {
            if (guards[axis] == no || axis == sizes.size || model[axis] == sizes[axis]) {
                if (axis == sizes.size && guards[axis] != no) visit(model)
                if (axis < sizes.size) model[axis] = 0
                axis--
                if (axis >= 0) model[axis]++
            } else {
                val node = nodes[guards[axis]]
                guards[axis + 1] = if (node is Branch && node.axis == axis) node.children[model[axis]] else guards[axis]
                axis++
            }
        }
    }

    /** The first satisfying assignment in input order. Skipped axes can take any value. */
    fun witness(path: Int): IntArray? {
        if (path == no) return null
        if (axisOrder != null && nodes[path] is Branch) return orderedWitness(path, axisOrder)
        val model = IntArray(sizes.size)
        var current = nodes[path]
        while (current is Branch) {
            val choice = current.children.indexOfFirst { it != no }
            model[current.axis] = choice
            current = nodes[current.children[choice]]
        }
        check((current as Leaf).value == true) { "Expected a Boolean path" }
        return model
    }

    /** Minimize one original input index at a time subject to the previously fixed
     * prefix. A subgraph skipping the requested input contributes zero if feasible.
     * Handles are topological because children are interned before their parent.
     * Work is bounded by the number of (relevant input, reachable node) pairs,
     * independently of the number of models accepted by the guard. */
    private fun orderedWitness(path: Int, order: IntArray): IntArray {
        val pending = ArrayDeque<Int>()
        val reachable = hashSetOf(path)
        val relevant = sortedSetOf<Int>()
        pending.addLast(path)
        while (pending.isNotEmpty()) {
            val node = nodes[pending.removeLast()] as? Branch ?: continue
            relevant.add(order[node.axis])
            for (child in node.children) if (reachable.add(child)) pending.addLast(child)
        }
        if (relevant.size.toLong() * reachable.size > maxNodes) {
            throw DiagramBudgetExceeded("Ordered witness exceeds $maxNodes distinct subproblems")
        }
        val handles = reachable.sorted()
        val model = IntArray(sizes.size)
        val impossible = Int.MAX_VALUE
        val best = HashMap<Int, Int>()
        for (target in relevant) {
            for (handle in handles) {
                best[handle] = when (val node = nodes[handle]) {
                    is Leaf -> if (node.value == true) 0 else impossible
                    is Branch -> {
                        val input = order[node.axis]
                        when {
                            input < target -> best.getValue(node.children[model[input]])
                            input == target -> node.children.indexOfFirst { best.getValue(it) != impossible }
                                .takeIf { it >= 0 } ?: impossible
                            else -> node.children.minOf { best.getValue(it) }
                        }
                    }
                }
            }
            model[target] = best.getValue(path)
            check(model[target] != impossible) { "Expected a satisfiable Boolean path" }
        }
        return model
    }

    // A product tree avoids storing a growing BigInteger suffix for every skipped axis.
    private val products: Array<BigInteger> by lazy {
        val tree = Array(2 * sizes.size) { BigInteger.ONE }
        for (i in sizes.indices) tree[sizes.size + i] = sizes[i].toBigInteger()
        for (i in sizes.size - 1 downTo 1) tree[i] = tree[2 * i] * tree[2 * i + 1]
        tree
    }
    private val counts = HashMap<Int, BigInteger>()

    private fun skipped(start: Int, end: Int): BigInteger {
        var total = BigInteger.ONE
        var left = start + sizes.size
        var right = end + sizes.size
        while (left < right) {
            if (left % 2 == 1) total *= products[left++]
            if (right % 2 == 1) total *= products[--right]
            left /= 2
            right /= 2
        }
        return total
    }

    /** Counts input assignments rather than leaves. Reduced diagrams may skip many axes. */
    fun cardinality(path: Int): BigInteger {
        if (singleton) return when (path) {
            yes -> BigInteger.ONE
            no -> BigInteger.ZERO
            else -> error("Expected a Boolean path")
        }
        fun axisOf(handle: Int) = (nodes[handle] as? Branch)?.axis ?: sizes.size

        val pending = ArrayDeque<Int>().apply { addLast(path) }
        while (pending.isNotEmpty()) {
            val handle = pending.last
            if (counts.containsKey(handle)) {
                pending.removeLast()
                continue
            }
            when (val node = nodes[handle]) {
                is Leaf -> counts[handle] = when (node.value) {
                    true -> BigInteger.ONE
                    false -> BigInteger.ZERO
                    else -> error("Expected a Boolean path")
                }
                is Branch -> {
                    val missing = node.children.filterNot(counts::containsKey)
                    if (missing.isNotEmpty()) {
                        missing.distinct().forEach(pending::addLast)
                        continue
                    }
                    var total = BigInteger.ZERO
                    for (child in node.children) {
                        total += skipped(node.axis + 1, axisOf(child)) * counts.getValue(child)
                    }
                    counts[handle] = total
                }
            }
            pending.removeLast()
        }
        return skipped(0, axisOf(path)) * counts.getValue(path)
    }
}
