package com.getajob.tracker.domain

import android.content.Context
import kotlinx.serialization.json.Json

/**
 * Offline Bangladesh administrative location hierarchy (`Division -> District -> Upazila/Thana`).
 * Loaded lazily from `assets/bd_locations.json` (8 Divisions, 64 Districts, 510 entries; zero network calls).
 * Provenance and completeness limitations are documented in `docs/LOCATION_DATA_PROVENANCE.md`.
 */
object BangladeshLocations {
    private const val ASSET_FILE = "bd_locations.json"
    private val json = Json { ignoreUnknownKeys = true }

    @Volatile
    private var cachedTree: Map<String, Map<String, List<String>>>? = null

    fun parseJson(raw: String): Map<String, Map<String, List<String>>> =
        runCatching {
            json.decodeFromString<Map<String, Map<String, List<String>>>>(raw)
        }.getOrDefault(emptyMap())

    fun load(context: Context): Map<String, Map<String, List<String>>> {
        cachedTree?.let { return it }
        synchronized(this) {
            cachedTree?.let { return it }
            val loaded = runCatching {
                context.applicationContext.assets.open(ASSET_FILE).bufferedReader().use { it.readText() }
            }.map(::parseJson).getOrDefault(emptyMap())
            cachedTree = loaded
            return loaded
        }
    }

    fun divisions(tree: Map<String, Map<String, List<String>>>): List<String> =
        tree.keys.sorted()

    fun districtsOf(tree: Map<String, Map<String, List<String>>>, division: String): List<String> {
        if (division.isBlank()) return emptyList()
        val matchKey = tree.keys.firstOrNull { it.equals(division.trim(), ignoreCase = true) } ?: return emptyList()
        return tree[matchKey]?.keys?.sorted().orEmpty()
    }

    fun upazilasOf(
        tree: Map<String, Map<String, List<String>>>,
        division: String,
        district: String
    ): List<String> {
        if (division.isBlank() || district.isBlank()) return emptyList()
        val divKey = tree.keys.firstOrNull { it.equals(division.trim(), ignoreCase = true) } ?: return emptyList()
        val distMap = tree[divKey] ?: return emptyList()
        val distKey = distMap.keys.firstOrNull { it.equals(district.trim(), ignoreCase = true) } ?: return emptyList()
        return distMap[distKey]?.sorted().orEmpty()
    }

    /** Filters options case-insensitively by query string. */
    fun filterOptions(options: List<String>, query: String): List<String> {
        val q = query.trim()
        if (q.isEmpty()) return options
        return options.filter { it.contains(q, ignoreCase = true) }
    }
}
