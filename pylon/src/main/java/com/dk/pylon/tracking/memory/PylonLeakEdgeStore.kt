package com.dk.pylon.tracking.memory

import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.util.ArrayDeque
import java.util.Collections
import java.util.IdentityHashMap

internal data class PylonLeakSuspect(
    val kind: String,
    val chain: String,
    val site: String,
    val confidence: String
)

/**
 * Bounded store of weak reference edges recorded by [PylonLeakProbe].
 *
 * Every holder and target is kept through [WeakReference], so the store can
 * never keep a destroyed Activity/Fragment alive. All reflection work happens
 * only when the monitor reports a retained object, on the `pylon-memory`
 * background thread, with hard node and time budgets.
 */
internal object PylonLeakEdgeStore {

    private const val MAX_EDGES = 512
    private const val MAX_SUSPECTS = 8
    private const val VERIFY_BUDGET_NANOS = 50_000_000L
    private const val SCAN_MAX_DEPTH = 2
    private const val SCAN_MAX_NODES = 48
    private const val COLLECTION_SCAN_LIMIT = 32

    private const val KIND_STATIC_FIELD = "static_field"
    private const val KIND_INSTANCE_FIELD = "instance_field"

    private data class Edge(
        val kind: String,
        val holderRef: WeakReference<Any>?,
        val holderName: String?,
        val owner: String?,
        val fieldName: String?,
        val targetRef: WeakReference<Any>,
        val site: String,
        val sourceLabel: String?,
        val detail: String?
    )

    private data class ScanNode(
        val value: Any,
        val path: String,
        val depth: Int
    )

    private val lock = Any()
    private val edges = ArrayDeque<Edge>()

    fun recordStaticField(owner: String, field: String, value: Any, site: String) {
        synchronized(lock) {
            addLocked(
                Edge(
                    kind = KIND_STATIC_FIELD,
                    holderRef = null,
                    holderName = owner,
                    owner = owner,
                    fieldName = field,
                    targetRef = WeakReference(value),
                    site = site,
                    sourceLabel = null,
                    detail = null
                )
            )
        }
    }

    fun recordInstanceField(holder: Any, owner: String, field: String, value: Any, site: String) {
        synchronized(lock) {
            addLocked(
                Edge(
                    kind = KIND_INSTANCE_FIELD,
                    holderRef = WeakReference(holder),
                    holderName = holder.javaClass.name,
                    owner = owner,
                    fieldName = field,
                    targetRef = WeakReference(value),
                    site = site,
                    sourceLabel = null,
                    detail = null
                )
            )
        }
    }

    fun recordCallback(
        kind: String,
        holder: Any?,
        sourceLabel: String?,
        target: Any,
        site: String,
        detail: String? = null
    ) {
        synchronized(lock) {
            addLocked(
                Edge(
                    kind = kind,
                    holderRef = holder?.let { WeakReference(it) },
                    holderName = holder?.javaClass?.name ?: sourceLabel,
                    owner = null,
                    fieldName = null,
                    targetRef = WeakReference(target),
                    site = site,
                    sourceLabel = sourceLabel,
                    detail = detail
                )
            )
        }
    }

    fun findSuspects(target: Any): List<PylonLeakSuspect> {
        val snapshot = synchronized(lock) { edges.toList() }
        if (snapshot.isEmpty()) return emptyList()

        val started = System.nanoTime()
        val suspects = LinkedHashMap<String, PylonLeakSuspect>()
        val targetClass = target.javaClass.name

        // Direct field edges targeting the leaked object.
        for (edge in snapshot) {
            if (suspects.size >= MAX_SUSPECTS || elapsed(started) > VERIFY_BUDGET_NANOS) break
            if (edge.kind != KIND_STATIC_FIELD && edge.kind != KIND_INSTANCE_FIELD) continue
            if (edge.targetRef.get() !== target) continue

            val verified = when (edge.kind) {
                KIND_STATIC_FIELD -> verifyStaticField(edge, target)
                else -> verifyInstanceField(edge, target)
            }
            if (!verified) continue

            val (chain, rooted) = buildFieldChain(edge, snapshot, target, targetClass)
            val confidence = if (edge.kind == KIND_STATIC_FIELD || rooted) "high" else "medium"
            addSuspect(
                suspects,
                PylonLeakSuspect(
                    kind = edge.kind,
                    chain = chain,
                    site = edge.site,
                    confidence = confidence
                )
            )
        }

        // Callback registration edges: Handler/Executor/View/Listener -> Runnable/Listener -> leaked object.
        for (edge in snapshot) {
            if (suspects.size >= MAX_SUSPECTS || elapsed(started) > VERIFY_BUDGET_NANOS) break
            if (edge.kind == KIND_STATIC_FIELD || edge.kind == KIND_INSTANCE_FIELD) continue
            val callback = edge.targetRef.get() ?: continue
            val path = findReferencePath(callback, target, SCAN_MAX_DEPTH) ?: continue
            val callbackClass = callback.javaClass.name
            val callbackPath = if (path.isEmpty()) callbackClass else "$callbackClass.$path"
            val prefix = callbackPrefix(edge)
            val chain = "$prefix -> $callbackPath -> $targetClass"
            val confidence = if (edge.kind == "handler" && edge.sourceLabel == "MainLooper") {
                "high"
            } else {
                "medium"
            }
            addSuspect(
                suspects,
                PylonLeakSuspect(
                    kind = edge.kind,
                    chain = if (edge.detail.isNullOrEmpty()) chain else "$chain (${edge.detail})",
                    site = edge.site,
                    confidence = confidence
                )
            )
        }

        return suspects.values.sortedBy { if (it.confidence == "high") 0 else 1 }
    }

    internal fun clearForTest() {
        synchronized(lock) { edges.clear() }
    }

    private fun addLocked(edge: Edge) {
        while (edges.size >= MAX_EDGES) {
            edges.removeFirst()
        }
        edges.addLast(edge)
    }

    private fun addSuspect(
        suspects: LinkedHashMap<String, PylonLeakSuspect>,
        suspect: PylonLeakSuspect
    ) {
        if (suspects.size >= MAX_SUSPECTS) return
        suspects.putIfAbsent(suspect.chain, suspect)
    }

    private fun callbackPrefix(edge: Edge): String = when (edge.kind) {
        "handler", "executor" -> edge.sourceLabel ?: edge.kind
        "view_post" -> "${edge.holderName ?: "View"}.post"
        else -> edge.holderName ?: edge.kind
    }

    private fun buildFieldChain(
        edge: Edge,
        snapshot: List<Edge>,
        target: Any,
        targetClass: String
    ): Pair<String, Boolean> {
        val field = edge.fieldName ?: "?"
        if (edge.kind == KIND_STATIC_FIELD) {
            return "${edge.owner}.$field -> $targetClass" to true
        }

        val holder = edge.holderRef?.get()
        val holderName = holder?.javaClass?.name ?: edge.holderName ?: edge.owner ?: "?"
        val base = "$holderName.$field -> $targetClass"
        if (holder == null) return base to false

        // Try to prepend a static root for singleton/cache holders.
        for (incoming in snapshot) {
            if (incoming.kind != KIND_STATIC_FIELD) continue
            if (incoming.targetRef.get() !== holder) continue
            if (!verifyStaticField(incoming, holder)) continue
            val root = "${incoming.owner}.${incoming.fieldName}"
            return "$root -> $base" to true
        }
        return base to false
    }

    private fun verifyStaticField(edge: Edge, target: Any): Boolean {
        val owner = edge.owner ?: return false
        val fieldName = edge.fieldName ?: return false
        return try {
            val clazz = Class.forName(owner, true, target.javaClass.classLoader)
            val field = findField(clazz, fieldName) ?: return false
            field.isAccessible = true
            field.get(null) === target
        } catch (_: Throwable) {
            false
        }
    }

    private fun verifyInstanceField(edge: Edge, target: Any): Boolean {
        val holder = edge.holderRef?.get() ?: return false
        val fieldName = edge.fieldName ?: return false
        return try {
            val field = findField(holder.javaClass, fieldName) ?: return false
            field.isAccessible = true
            field.get(holder) === target
        } catch (_: Throwable) {
            findReferencePath(holder, target, 1) != null
        }
    }

    private fun findReferencePath(root: Any, target: Any, maxDepth: Int): String? {
        if (root === target) return ""
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        val queue = ArrayDeque<ScanNode>()
        visited.add(root)
        queue.addLast(ScanNode(root, "", 0))
        var scanned = 0

        while (queue.isNotEmpty() && scanned < SCAN_MAX_NODES) {
            val node = queue.removeFirst()
            if (node.depth >= maxDepth) continue
            val fields = try {
                node.value.javaClass.declaredFields
            } catch (_: Throwable) {
                continue
            }
            for (field in fields) {
                if (Modifier.isStatic(field.modifiers)) continue
                if (field.type.isPrimitive) continue
                if (field.type == String::class.java || field.type == Class::class.java) continue
                scanned++
                if (scanned > SCAN_MAX_NODES) break
                val value = try {
                    field.isAccessible = true
                    field.get(node.value)
                } catch (_: Throwable) {
                    null
                } ?: continue
                val path = if (node.path.isEmpty()) field.name else "${node.path}.${field.name}"
                if (value === target) return path
                if (node.depth + 1 >= maxDepth) continue

                when (value) {
                    is Array<*> -> {
                        val limit = minOf(value.size, COLLECTION_SCAN_LIMIT)
                        for (index in 0 until limit) {
                            val item = value[index]
                            if (item === target) return "$path[$index]"
                            if (item != null && visited.add(item)) {
                                queue.addLast(ScanNode(item, "$path[$index]", node.depth + 1))
                            }
                        }
                    }

                    is Map<*, *> -> {
                        var count = 0
                        for ((key, item) in value) {
                            if (count++ >= COLLECTION_SCAN_LIMIT) break
                            if (key === target) return "$path.key"
                            if (item === target) return "$path[value]"
                            if (key != null && visited.add(key)) {
                                queue.addLast(ScanNode(key, "$path.key", node.depth + 1))
                            }
                            if (item != null && visited.add(item)) {
                                queue.addLast(ScanNode(item, "$path[value]", node.depth + 1))
                            }
                        }
                    }

                    is Iterable<*> -> {
                        var count = 0
                        for (item in value) {
                            if (count >= COLLECTION_SCAN_LIMIT) break
                            if (item === target) return "$path[$count]"
                            if (item != null && visited.add(item)) {
                                queue.addLast(ScanNode(item, "$path[$count]", node.depth + 1))
                            }
                            count++
                        }
                    }

                    else -> {
                        val name = value.javaClass.name
                        val traversable = !name.startsWith("java.") &&
                            !name.startsWith("javax.") &&
                            !name.startsWith("android.") &&
                            !name.startsWith("androidx.")
                        if (traversable && visited.add(value)) {
                            queue.addLast(ScanNode(value, path, node.depth + 1))
                        }
                    }
                }
            }
        }
        return null
    }

    private fun findField(clazz: Class<*>, name: String): Field? {
        var current: Class<*>? = clazz
        while (current != null) {
            try {
                return current.getDeclaredField(name)
            } catch (_: NoSuchFieldException) {
                current = current.superclass
            } catch (_: Throwable) {
                return null
            }
        }
        return null
    }

    private fun elapsed(startedNanos: Long): Long = System.nanoTime() - startedNanos
}
