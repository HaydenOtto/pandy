// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.io

import io.github.gccammelli.pandy.studio.layers.Adaptive
import io.github.gccammelli.pandy.studio.layers.HeightRange
import io.github.gccammelli.pandy.studio.layers.LayerHeights
import io.github.gccammelli.pandy.studio.layers.LayerPlanner
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Layer heights in a 3MF. Objects are numbered from 1 in the order of the model's objects, as Bambu Studio and
 * OrcaSlicer number them:
 * * Metadata/layer_heights_profile.txt, the engines' height profile: one line per object, "object_id=1|z;h;z;h…";
 * * Metadata/layer_config_ranges.xml, their height range modifiers (only the layer height is read);
 * * Metadata/pandy_layer_heights.json, Pandy's own settings (adaptive, smoothing, ranges), which the engines ignore.
 */
object LayerFiles {
    const val PROFILE = "Metadata/layer_heights_profile.txt"
    const val RANGES = "Metadata/layer_config_ranges.xml"
    const val PANDY = "Metadata/pandy_layer_heights.json"
    private val json = Json { ignoreUnknownKeys = true }

    fun write(objects: List<SceneObject>, profiles: List<List<Double>?>): List<Pair<String, ByteArray>> {
        val out = ArrayList<Pair<String, ByteArray>>()
        val lines = profiles.mapIndexedNotNull { i, p -> p?.takeIf { i < objects.size }?.let { "object_id=${i + 1}|${LayerPlanner.format(it)}" } }
        if (lines.isNotEmpty()) out += PROFILE to (lines.joinToString("\n") + "\n").encodeToByteArray()
        // A uniform object that carries a profile (a prime tower's shared stack) says so, or it would reopen as variable.
        val settings = objects.mapIndexedNotNull { i, o -> if (!o.layers.isUniform || profiles.getOrNull(i) != null) encode(i + 1, o.layers) else null }
        if (settings.isNotEmpty()) out += PANDY to buildJsonObject { put("version", 1); put("objects", JsonArray(settings)) }.toString().encodeToByteArray()
        return out
    }

    /** Each object's layer heights by its 3MF object id; [order] is the root model's object ids in document order. */
    fun read(entries: Map<String, ByteArray>, order: List<String>): Map<String, LayerHeights> {
        fun entry(name: String) = entries.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.decodeToString()
        val byIndex = HashMap<Int, LayerHeights>()
        entry(RANGES)?.let { xml -> ranges(xml).forEach { (i, r) -> byIndex[i] = LayerHeights(ranges = r) } }
        entry(PROFILE)?.let { text ->
            for (line in text.lineSequence()) {
                val (key, values) = line.split('|').takeIf { it.size == 2 } ?: continue
                val i = key.substringAfter("object_id=", "").trim().toIntOrNull()?.takeIf { it > 0 } ?: continue
                val p = LayerPlanner.parse(values) ?: continue
                if (p.size <= 4 || (2 until p.size step 2).any { p[it] < p[it - 2] } || (1 until p.size step 2).any { !(p[it] > 0 && p[it] < 10) }) continue
                byIndex[i] = (byIndex[i] ?: LayerHeights.UNIFORM).copy(imported = p)
            }
        }
        // Pandy's own settings describe how the profile was made: they replace what was read from the engines' files.
        entry(PANDY)?.let { text ->
            runCatching { json.parseToJsonElement(text).jsonObject["objects"]?.jsonArray }.getOrNull()?.forEach { e ->
                val o = e as? JsonObject ?: return@forEach
                val i = (o["id"] as? JsonPrimitive)?.intOrNull ?: return@forEach
                // A record that says nothing usable (and isn't an explicit "uniform") keeps what the engines' files said.
                decode(o).takeIf { !it.isUniform || o["uniform"] == JsonPrimitive(true) }?.let { byIndex[i] = it }
            }
        }
        return byIndex.mapNotNull { (i, l) -> order.getOrNull(i - 1)?.let { it to l } }.toMap()
    }

    private fun encode(id: Int, l: LayerHeights) = buildJsonObject {
        put("id", id)
        if (l.isUniform) put("uniform", true)
        l.adaptive?.let { a -> put("adaptive", buildJsonObject { put("quality", a.quality); put("smoothing", a.smoothing); put("keep_min", a.keepMin) }) }
        if (l.ranges.isNotEmpty()) put("ranges", JsonArray(l.ranges.map { r -> buildJsonObject { put("from", r.from); put("to", r.to); put("height", r.height) } }))
        l.imported?.let { put("imported", JsonArray(it.map(::JsonPrimitive))) }
    }

    /** A finite number in [o] at [key]: null when missing, not a number, NaN or infinite. */
    private fun number(o: JsonObject, key: String): Double? = (o[key] as? JsonPrimitive)?.content?.toDoubleOrNull()?.takeIf { it.isFinite() }

    /** Numbers of a JSON array, or null when it isn't one or any item isn't a number. */
    private fun numbers(e: kotlinx.serialization.json.JsonElement?): List<Double>? =
        (e as? JsonArray)?.map { (it as? JsonPrimitive)?.content?.toDoubleOrNull() ?: return null }

    private fun decode(o: JsonObject): LayerHeights {
        val a = o["adaptive"] as? JsonObject
        return LayerHeights(
            adaptive = a?.let {
                Adaptive((number(it, "quality") ?: 0.5).coerceIn(0.0, 1.0), (number(it, "smoothing")?.toInt() ?: 0).coerceIn(0, Adaptive.MAX_SMOOTHING),
                    (it["keep_min"] as? JsonPrimitive)?.booleanOrNull == true)
            },
            // A bad value drops only its own range or profile, not the object's other settings.
            ranges = (o["ranges"] as? JsonArray)?.mapNotNull { r ->
                val v = (r as? JsonObject)?.let { ro -> listOf("from", "to", "height").map { number(ro, it) ?: return@mapNotNull null } } ?: return@mapNotNull null
                HeightRange(v[0], v[1], v[2])
            }.orEmpty(),
            imported = numbers(o["imported"])?.takeIf { it.size >= 6 && it.size % 2 == 0 },
        )
    }

    /** The layer heights of layer_config_ranges.xml: object number to its ranges that set "layer_height". */
    private fun ranges(xml: String): Map<Int, List<HeightRange>> {
        val out = HashMap<Int, List<HeightRange>>()
        Regex("""<object\s+id="(\d{1,9})"\s*>(.*?)</object>""", RegexOption.DOT_MATCHES_ALL).findAll(xml).forEach { obj ->
            val id = obj.groupValues[1].toInt()
            val list = Regex("""<range\b([^>]*?)(?<!/)>(.*?)</range>""", RegexOption.DOT_MATCHES_ALL).findAll(obj.groupValues[2]).mapNotNull { r ->
                fun attr(name: String) = Regex("""\b$name\s*=\s*"([^"]*)"""").find(r.groupValues[1])?.groupValues?.get(1)?.toDoubleOrNull()
                val h = Regex("""<option\s+opt_key="layer_height"\s*>\s*([^<\s]+)\s*</option>""").find(r.groupValues[2])?.groupValues?.get(1)?.toDoubleOrNull()
                val lo = attr("min_z"); val hi = attr("max_z")
                if (h == null || lo == null || hi == null || hi <= lo || h <= 0) null else HeightRange(lo, hi, h)
            }.toList()
            if (list.isNotEmpty()) out[id] = list
        }
        return out
    }
}
