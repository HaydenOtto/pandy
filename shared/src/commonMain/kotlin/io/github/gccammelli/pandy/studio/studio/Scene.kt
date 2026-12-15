// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.studio

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import io.github.gccammelli.pandy.studio.gcode.GcodeModel
import io.github.gccammelli.pandy.studio.io.SceneObject
import io.github.gccammelli.pandy.studio.model.Box
import io.github.gccammelli.pandy.studio.model.Mat4
import io.github.gccammelli.pandy.studio.model.Mesh
import io.github.gccammelli.pandy.studio.model.Vec3

/**
 * The printable area: a rectangle from (originX, originY), as Bambu presets give it ("printable_area"). [exclude] is the
 * corner nothing may be placed on ("bed_exclude_area", e.g. the X1's 18 x 28 mm cutter zone); [plate] the printer's own
 * plate model, in bed coordinates, when the slicer plugin has one.
 */
data class Bed(
    val originX: Float = 0f, val originY: Float = 0f, val width: Float = 256f, val depth: Float = 256f, val height: Float = 256f,
    val exclude: List<Pair<Float, Float>> = emptyList(), val plate: io.github.gccammelli.pandy.studio.model.Mesh? = null,
) {
    val centerX get() = originX + width / 2
    val centerY get() = originY + depth / 2
    /** The same printable volume, whatever plate model is drawn (the camera frames this). */
    val area get() = copy(plate = null)
    /** Whether the rectangle from (x0, y0) to (x1, y1) overlaps the no-go zone. */
    fun excludes(x0: Float, y0: Float, x1: Float, y1: Float): Boolean {
        if (exclude.size < 3) return false
        val ex0 = exclude.minOf { it.first }; val ey0 = exclude.minOf { it.second }; val ex1 = exclude.maxOf { it.first }; val ey1 = exclude.maxOf { it.second }
        return x0 < ex1 - 0.01f && x1 > ex0 + 0.01f && y0 < ey1 - 0.01f && y1 > ey0 + 0.01f
    }

    companion object {
        /** From a printer preset's printable_area ("0x0", "256x0", "256x256", "0x256"), printable_height and bed_exclude_area. */
        fun of(area: List<String>?, height: String?, exclude: List<String>? = null): Bed {
            fun points(list: List<String>?) = list.orEmpty().mapNotNull { p -> p.split('x').takeIf { it.size == 2 }?.let { (a, b) -> a.toFloatOrNull()?.let { x -> b.toFloatOrNull()?.let { y -> x to y } } } }
            val pts = points(area); val h = height?.toFloatOrNull() ?: 256f
            val zone = points(exclude).takeIf { it.size >= 3 }.orEmpty()
            if (pts.isEmpty()) return Bed(height = h, exclude = zone)
            val minX = pts.minOf { it.first }; val minY = pts.minOf { it.second }
            return Bed(minX, minY, pts.maxOf { it.first } - minX, pts.maxOf { it.second } - minY, h, zone)
        }
    }
}

/**
 * A model on the plate. Its mesh is kept as loaded, centred on its own footprint; the placement is a position on the
 * bed, a rotation (Z for spinning, X/Y for laying a face down) and a scale. The object always sits on the bed: its
 * lowest point after rotation and scale is at Z 0, as Bambu Studio keeps it.
 */
class PlateObject(val id: Long, name: String, val mesh: Mesh) {
    var name by mutableStateOf(name)
    var x by mutableStateOf(0f)
    var y by mutableStateOf(0f)
    var rotX by mutableStateOf(0f)
    var rotY by mutableStateOf(0f)
    var rotZ by mutableStateOf(0f)
    var scale by mutableStateOf(Vec3(1f, 1f, 1f))
    /** 0-based filament (AMS slot in the job) this object prints with. */
    var filament by mutableIntStateOf(0)
    /** How this object's layer heights are made: uniform, adaptive, ranges or a profile from its file. */
    var layers by mutableStateOf(io.github.gccammelli.pandy.studio.layers.LayerHeights.UNIFORM)

    private fun orientation() = Mat4.rotationZ(rotZ) * Mat4.rotationY(rotY) * Mat4.rotationX(rotX) * Mat4.scale(scale.x, scale.y, scale.z)

    /** Bounds after rotation and scale, before moving on the bed. */
    fun localBounds(): Box = mesh.transformed(orientation()).bounds()

    fun transform(): Mat4 {
        val b = localBounds()
        return Mat4.translation(x - b.center.x, y - b.center.y, -b.min.z) * orientation()
    }

    fun worldBounds(): Box = mesh.transformed(transform()).bounds()

    private var footprintMemo: Pair<List<Any>, Pair<List<io.github.gccammelli.pandy.studio.model.P2>, Double>>? = null

    /**
     * The object's outline on the bed (convex hull of its placed mesh) and its height, for the by-object check. Kept
     * until the object moves, turns or is scaled: a drag asks for it at every frame.
     */
    fun footprint(): Pair<List<io.github.gccammelli.pandy.studio.model.P2>, Double> {
        val key = listOf(x, y, rotX, rotY, rotZ, scale)
        footprintMemo?.let { (k, v) -> if (k == key) return v }
        val placed = mesh.transformed(transform())
        val p = placed.positions
        val pts = (0 until placed.vertexCount).map { io.github.gccammelli.pandy.studio.model.P2(p[it * 3].toDouble(), p[it * 3 + 1].toDouble()) }
        val out = io.github.gccammelli.pandy.studio.model.Planar.hull(pts) to placed.bounds().size.z.toDouble()
        footprintMemo = key to out
        return out
    }

    fun copy(newId: Long) = PlateObject(newId, name, mesh).also {
        it.x = x; it.y = y; it.rotX = rotX; it.rotY = rotY; it.rotZ = rotZ; it.scale = scale; it.filament = filament; it.layers = layers
    }

    companion object {
        /** Re-centres a loaded mesh on its footprint so placement is about the object's middle. */
        fun of(id: Long, obj: SceneObject): PlateObject {
            val world = obj.mesh.transformed(obj.transform)
            val b = world.bounds()
            val centred = world.transformed(Mat4.translation(-b.center.x, -b.center.y, -b.min.z))
            return PlateObject(id, obj.name, centred).also { it.x = b.center.x; it.y = b.center.y; it.layers = obj.layers }
        }
    }
}

enum class ViewMode { PREPARE, PREVIEW }

/** One build plate of the project: its objects, and the name the project gave it (blank when it has none). */
class ScenePlate(name: String = "") {
    var name by mutableStateOf(name)
    val objects = mutableStateListOf<PlateObject>()
}

/**
 * Everything the 3D view draws: the plate being edited ([current]) of the project's [plates], each sliced on its own as
 * in Bambu Studio. Changes bump [version], which the view watches to redraw.
 */
class Scene {
    val plates = mutableStateListOf(ScenePlate())
    var current by mutableIntStateOf(0); private set
    /** The objects of the plate being edited. */
    val objects get() = plates[current.coerceIn(0, plates.lastIndex)].objects
    /** Objects on every plate. */
    val allObjects get() = plates.flatMap { it.objects }
    var selected by mutableStateOf<Long?>(null)
    var bed by mutableStateOf(Bed())
    var mode by mutableStateOf(ViewMode.PREPARE)
    var preview by mutableStateOf<GcodeModel?>(null)
    /** Visible preview layers, 1-based inclusive. */
    var layerLow by mutableIntStateOf(1)
    var layerHigh by mutableIntStateOf(Int.MAX_VALUE)
    /** Filament colours as #RRGGBB, by filament index. */
    var colors by mutableStateOf(listOf("#E0409C"))
    var version by mutableIntStateOf(0)
    private var nextId = 1L

    fun touch() { version++ }
    fun newId() = nextId++
    val selection get() = objects.firstOrNull { it.id == selected }

    fun add(o: PlateObject) { objects.add(o); selected = o.id; touch() }
    fun remove(id: Long) { plates.forEach { p -> p.objects.removeAll { it.id == id } }; if (selected == id) selected = null; touch() }

    /** Edits plate [index] (0-based); the selection stays with the plate it was on. */
    fun selectPlate(index: Int) {
        require(index in plates.indices) { "There is no plate ${index + 1}." }
        if (index == current) return
        current = index; selected = null; touch()
    }

    /** Adds an empty plate after the others; its index. */
    fun addPlate(name: String = ""): Int { plates.add(ScenePlate(name)); return plates.lastIndex }

    /** Removes plate [index]; the last plate left is emptied instead, so there is always one to edit. */
    fun removePlate(index: Int) {
        require(index in plates.indices) { "There is no plate ${index + 1}." }
        Snapshot.withMutableSnapshot { // readers never see the list and [current] out of step
            if (plates.size == 1) { plates[0].objects.clear(); plates[0].name = "" }
            else {
                val next = if (index < current || current == plates.lastIndex) current - 1 else current
                plates.removeAt(index); current = next.coerceIn(0, plates.lastIndex)
            }
            if (plates.size == 1 || index == current || objects.none { it.id == selected }) selected = null
        }
        touch()
    }

    /** Puts these plates in place of the current ones and edits plate [select]. */
    fun replacePlates(with: List<ScenePlate>, select: Int = 0) {
        require(with.isNotEmpty()) { "A project needs a plate." }
        Snapshot.withMutableSnapshot { plates.clear(); plates.addAll(with); current = select.coerceIn(0, plates.lastIndex); selected = null }
        touch()
    }

    /** Moves object [id] from the plate being edited to plate [target], where it keeps its place on the bed. */
    fun moveToPlate(id: Long, target: Int) {
        require(target in plates.indices) { "There is no plate ${target + 1}." }
        if (target == current) return
        val o = objects.firstOrNull { it.id == id } ?: return
        objects.remove(o); plates[target].objects.add(o)
        if (selected == id) selected = null
        touch()
    }

    /**
     * Lays objects out in rows from the bed's front-left corner, [gap] mm apart (8 by default), largest first (a simple
     * arrange), then centres the layout on the bed.
     */
    fun arrange(gap: Float = 8f, inOrder: Boolean = false, rowEndsAfter: (PlateObject) -> Boolean = { false }) {
        val margin = minOf(gap, 8f)
        var cx = bed.originX + margin; var cy = bed.originY + margin; var row = 0f
        // Largest first; or in the plate's order, with a new row after each object [rowEndsAfter] picks.
        val placing = if (inOrder) objects.toList() else objects.sortedByDescending { it.localBounds().size.let { s -> s.x * s.y } }
        var breakNext = false
        for (o in placing) {
            val s = o.localBounds().size
            if ((breakNext || cx + s.x > bed.originX + bed.width - margin) && cx > bed.originX + margin) { cx = bed.originX + margin; cy += row + gap; row = 0f }
            o.x = cx + s.x / 2; o.y = cy + s.y / 2
            cx += s.x + gap; row = maxOf(row, s.y)
            breakNext = rowEndsAfter(o)
        }
        // Centre the whole layout on the bed.
        val all = objects.map { it.worldBounds() }.reduceOrNull { a, b -> a.union(b) } ?: return
        val dx = bed.centerX - all.center.x; val dy = bed.centerY - all.center.y
        objects.forEach { it.x += dx; it.y += dy }
        touch()
    }

    /**
     * Puts the plate's objects in print order for printing one after another: lowest first, so each is shorter than
     * what prints after it and the tallest prints last (the order the slicer gets them in is the order they print).
     */
    fun orderByHeight() {
        val sorted = objects.sortedBy { it.worldBounds().size.z }
        if (sorted == objects.toList()) return
        Snapshot.withMutableSnapshot { objects.clear(); objects.addAll(sorted) }
        touch()
    }

    /** Objects that stick out of the printable volume or sit on its no-go zone (they would not slice as placed). */
    fun outside(): List<PlateObject> = objects.filter { o ->
        val b = o.worldBounds()
        b.min.x < bed.originX - 0.01f || b.min.y < bed.originY - 0.01f || b.max.x > bed.originX + bed.width + 0.01f ||
            b.max.y > bed.originY + bed.depth + 0.01f || b.max.z > bed.height + 0.01f || bed.excludes(b.min.x, b.min.y, b.max.x, b.max.y)
    }

    /** The plate being edited as the slicer gets it: every object with its final placement. */
    fun sceneObjects(): List<SceneObject> = objects.map { SceneObject(it.name, it.mesh, it.transform(), it.layers) }
}
