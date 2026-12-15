package app.aaps.plugins.aps.openAPSBoost

/**
 * The Boost models ship as Java resources (see `boostModels` in `plugins/aps/build.gradle.kts`),
 * so they are read without a `Context`, the same way as the AIMI UAM model.
 */
internal actual fun readBoostModelText(path: String): String? =
    BoostTreeModel::class.java.getResourceAsStream("/$path")?.use { it.readBytes().decodeToString() }
