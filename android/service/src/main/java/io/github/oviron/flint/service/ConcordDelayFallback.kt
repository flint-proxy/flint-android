package io.github.oviron.flint.service

import com.google.gson.JsonArray
import com.google.gson.JsonObject

/**
 * What an older Concord, one without `delay.runGroups`, is asked instead: a
 * `delay.run` for each URL. It answers under the names it is given, so the
 * groups are opened down to their servers, each tested at the URL of the group
 * that holds it: that is where the app looks for the delay of a server and of
 * every group that leads to it.
 */
internal object ConcordDelayFallback {
    /** The params of each `delay.run` for [asked], those of a `delay.runGroups`; [groups] is the core's `proxy.groups`. */
    fun runs(asked: JsonObject, groups: JsonObject?): List<JsonObject> {
        val known = groups?.getAsJsonArray("groups")?.map { it.asJsonObject }?.associateBy { it.text("name") }.orEmpty()
        val byUrl = LinkedHashMap<String, LinkedHashSet<String>>()
        for (group in reached(asked.names("groups"), known)) {
            val url = group.text("testUrl").ifEmpty { asked.text("url") }
            // Load balancing leads to no one server, so it has a delay of its own.
            val tested = group.names("all").filter { known[it]?.text("now").isNullOrEmpty() }
            if (tested.isNotEmpty()) byUrl.getOrPut(url) { LinkedHashSet() }.addAll(tested)
        }
        return byUrl.map { (url, names) ->
            JsonObject().apply {
                add("proxies", JsonArray().apply { names.forEach(::add) })
                if (url.isNotEmpty()) addProperty("url", url)
                asked.get("timeout")?.let { add("timeout", it) }
            }
        }
    }

    /** The groups named by [roots] and those inside them, each once. */
    private fun reached(roots: List<String>, known: Map<String, JsonObject>): Collection<JsonObject> {
        val found = LinkedHashMap<String, JsonObject>()
        val open = ArrayDeque(roots)
        while (open.isNotEmpty()) {
            val name = open.removeFirst()
            val group = known[name]
            if (group != null && found.put(name, group) == null) open.addAll(group.names("all"))
        }
        return found.values
    }

    private fun JsonObject.text(key: String): String = get(key)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()

    private fun JsonObject.names(key: String): List<String> =
        get(key)?.takeIf { it.isJsonArray }?.asJsonArray?.map { it.asString }.orEmpty()
}
