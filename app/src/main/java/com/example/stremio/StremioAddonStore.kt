package com.example.stremio

import org.json.JSONArray
import org.json.JSONObject

object StremioAddonStore {

    fun encode(addons: List<StremioAddon>): String {
        val arr = JSONArray()
        addons.forEach { addon ->
            val obj = JSONObject()
                .put("id", addon.id)
                .put("name", addon.name)
                .put("version", addon.version)
                .put("description", addon.description)
                .put("manifestUrl", addon.manifestUrl)
                .put("baseUrl", addon.baseUrl)
                .put("logoUrl", addon.logoUrl ?: "")
                .put("enabled", addon.enabled)
                .put("resources", JSONArray(addon.resources.toList()))
                .put("types", JSONArray(addon.types.toList()))
                .put("idPrefixes", JSONArray(addon.idPrefixes))
                .put("streamTypes", JSONArray(addon.streamTypes.toList()))
                .put("streamIdPrefixes", JSONArray(addon.streamIdPrefixes))
            val catalogsArr = JSONArray()
            addon.catalogs.forEach { cat ->
                catalogsArr.put(
                    JSONObject()
                        .put("type", cat.type)
                        .put("id", cat.id)
                        .put("name", cat.name)
                        .put("supportsSearch", cat.supportsSearch)
                )
            }
            obj.put("catalogs", catalogsArr)
            arr.put(obj)
        }
        return arr.toString()
    }

    fun decode(raw: String?): List<StremioAddon> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val result = mutableListOf<StremioAddon>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id").trim()
                val name = obj.optString("name").trim()
                val manifestUrl = obj.optString("manifestUrl").trim()
                val baseUrl = obj.optString("baseUrl").trim()
                if (id.isBlank() || name.isBlank() || manifestUrl.isBlank()) continue

                val resources = mutableSetOf<String>()
                obj.optJSONArray("resources")?.let { rArr ->
                    for (j in 0 until rArr.length()) {
                        rArr.optString(j).takeIf { it.isNotBlank() }?.let(resources::add)
                    }
                }
                val types = mutableSetOf<String>()
                obj.optJSONArray("types")?.let { tArr ->
                    for (j in 0 until tArr.length()) {
                        tArr.optString(j).takeIf { it.isNotBlank() }?.let(types::add)
                    }
                }
                val idPrefixes = mutableListOf<String>()
                obj.optJSONArray("idPrefixes")?.let { pArr ->
                    for (j in 0 until pArr.length()) {
                        pArr.optString(j).takeIf { it.isNotBlank() }?.let(idPrefixes::add)
                    }
                }
                val catalogs = mutableListOf<StremioCatalogRef>()
                obj.optJSONArray("catalogs")?.let { cArr ->
                    for (j in 0 until cArr.length()) {
                        val c = cArr.optJSONObject(j) ?: continue
                        val cType = c.optString("type")
                        val cId = c.optString("id")
                        if (cType.isNotBlank() && cId.isNotBlank()) {
                            catalogs.add(
                                StremioCatalogRef(
                                    type = cType,
                                    id = cId,
                                    name = c.optString("name").ifBlank { cType },
                                    supportsSearch = c.optBoolean("supportsSearch", false)
                                )
                            )
                        }
                    }
                }
                val streamTypes = mutableSetOf<String>()
                obj.optJSONArray("streamTypes")?.let { tArr ->
                    for (j in 0 until tArr.length()) {
                        tArr.optString(j).takeIf { it.isNotBlank() }?.let(streamTypes::add)
                    }
                }
                val streamIdPrefixes = mutableListOf<String>()
                obj.optJSONArray("streamIdPrefixes")?.let { pArr ->
                    for (j in 0 until pArr.length()) {
                        pArr.optString(j).takeIf { it.isNotBlank() }?.let(streamIdPrefixes::add)
                    }
                }
                result.add(
                    StremioAddon(
                        id = id,
                        name = name,
                        version = obj.optString("version", "1.0.0"),
                        description = obj.optString("description"),
                        manifestUrl = manifestUrl,
                        baseUrl = baseUrl.ifBlank { manifestUrl.substringBefore('?').replace(Regex("/manifest\\.json$", RegexOption.IGNORE_CASE), "").trimEnd('/') },
                        logoUrl = obj.optString("logoUrl").takeIf { it.isNotBlank() },
                        resources = resources,
                        types = types,
                        idPrefixes = idPrefixes,
                        catalogs = catalogs,
                        enabled = obj.optBoolean("enabled", true),
                        streamTypes = streamTypes,
                        streamIdPrefixes = streamIdPrefixes
                    )
                )
            }
            result
        }.getOrDefault(emptyList())
    }
}
