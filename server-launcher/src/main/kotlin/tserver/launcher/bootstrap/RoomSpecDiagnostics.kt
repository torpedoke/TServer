package tserver.launcher.bootstrap

import tserver.runtime.plugin.PluginCatalog
import tserver.runtime.plugin.PluginLifecycle

/** Read-only offerings, not imports or grants. Stable pins are copyable into server.properties. */
internal fun roomRecommendationReport(catalog: PluginCatalog): String = buildList {
    catalog.forLifecycle(PluginLifecycle.ROOM).sortedBy { it.id }.forEach { descriptor ->
        descriptor.roomSpecMetadata.recommendations.toSortedMap().forEach { (name, recommendation) ->
            add(descriptor.id + ":" + name + "@" + descriptor.version + "#" + recommendation.digest + "\n" +
                recommendation.fields.toSortedMap().entries.joinToString("\n") { "  " + it.key + "=" + it.value })
        }
    }
}.joinToString("\n").ifEmpty { "没有可导入的房间推荐。" }
