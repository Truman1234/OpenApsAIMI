package app.aaps.plugins.aps.openAPSBoost

import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.concurrent.Volatile
import kotlin.math.exp

/**
 * Reads the text of a bundled Boost model file, for example `boost/hypo_risk_model.json`.
 * Returns null when the file is not there. See `BoostModelFiles.*.kt` for each platform.
 */
internal expect fun readBoostModelText(path: String): String?

/**
 * A gradient-boosted tree ensemble (LightGBM, exported as JSON by the Boost project).
 *
 * The score is the sum of the leaves, put through the logistic function, as in the Boost build.
 * Shared by [BoostRiskModel] and [BoostMealModel], which in Boost were two copies of this code.
 */
internal class BoostTreeModel(val featureNames: List<String>, private val trees: List<Node>) {

    sealed class Node {
        class Leaf(val value: Double) : Node()
        class Split(val feature: Int, val threshold: Double, val left: Node, val right: Node) : Node()
    }

    val treeCount: Int get() = trees.size

    fun score(features: DoubleArray): Double {
        var raw = 0.0
        for (tree in trees) raw += walk(tree, features)
        return 1.0 / (1.0 + exp(-raw))
    }

    private fun walk(node: Node, features: DoubleArray): Double {
        var n = node
        while (true) {
            n = when (n) {
                is Node.Leaf  -> return n.value
                is Node.Split -> if (features[n.feature] <= n.threshold) n.left else n.right
            }
        }
    }

    companion object {

        private val json = Json { ignoreUnknownKeys = true }

        /** Parses the Boost JSON model format. Throws on a broken file. */
        fun parse(text: String): BoostTreeModel {
            val root = json.parseToJsonElement(text).jsonObject
            val names = root.getValue("feature_names").jsonArray.map { it.jsonPrimitive.content }
            val trees = (root.getValue("trees") as JsonArray).map { parseNode(it.jsonObject) }
            return BoostTreeModel(names, trees)
        }

        private fun parseNode(o: JsonObject): Node {
            o["leaf"]?.let { return Node.Leaf(it.jsonPrimitive.double) }
            return Node.Split(
                feature = o.getValue("feature").jsonPrimitive.int,
                threshold = o.getValue("threshold").jsonPrimitive.double,
                left = parseNode(o.getValue("left").jsonObject),
                right = parseNode(o.getValue("right").jsonObject),
            )
        }
    }
}

/** Loads a model once, on first use. A missing or broken file gives null and is logged once. */
internal class LazyBoostModel(
    private val path: String,
    private val aapsLogger: AAPSLogger,
    private val read: (String) -> String? = ::readBoostModelText
) {

    @Volatile private var attempted = false
    @Volatile private var model: BoostTreeModel? = null

    fun get(): BoostTreeModel? {
        if (attempted) return model
        attempted = true
        model = try {
            val text = read(path)
            if (text == null) {
                aapsLogger.info(LTag.APS, "Boost model not found: $path")
                null
            } else {
                BoostTreeModel.parse(text).also {
                    aapsLogger.info(LTag.APS, "Boost model loaded: $path, ${it.treeCount} trees, ${it.featureNames.size} features")
                }
            }
        } catch (e: Exception) {
            aapsLogger.error(LTag.APS, "Boost model failed to load: $path: ${e.message}")
            null
        }
        return model
    }
}

/**
 * Hypo risk model of Boost: P(hypo in the next 4 h). Same public calls as Boost's `BoostRiskModel`.
 *
 * The v13 shadow model of Boost is not shipped: it only wrote a second score to Nightscout and never
 * changed a dose. [predictShadow] therefore always answers null.
 */
class BoostRiskModel internal constructor(private val source: LazyBoostModel) {

    constructor(aapsLogger: AAPSLogger) : this(LazyBoostModel("boost/hypo_risk_model.json", aapsLogger))

    @Volatile private var lastFeatures: DoubleArray? = null

    fun getFeatureNames(): List<String>? = source.get()?.featureNames

    fun isLoaded(): Boolean = source.get() != null

    fun getTreeCount(): Int = source.get()?.treeCount ?: 0

    /** The old 8-feature call, used when the loaded model declares 8 features. */
    fun predictHypoRisk(
        cgmMgdl: Double,
        iobTotal: Double,
        iobBasal: Double,
        bgAboveTarget: Double,
        directionNum: Double,
        hour: Int,
        iobActivity: Double,
        insulinReq: Double
    ): Double? = predict(doubleArrayOf(cgmMgdl, iobTotal, iobBasal, bgAboveTarget, directionNum, hour.toDouble(), iobActivity, insulinReq))

    /** Scores a full feature vector. Null when the model is missing or the size does not match. */
    fun predict(features: DoubleArray): Double? {
        val m = source.get() ?: return null
        if (features.size != m.featureNames.size) return null
        lastFeatures = features.copyOf()
        return m.score(features)
    }

    /**
     * Scores the last feature vector again with the IOB moved to [projectedIob], as Boost does for
     * its post-SMB risk check. The SMB-related features move with it.
     */
    fun predictAtProjectedIob(projectedIob: Double): Double? {
        val m = source.get() ?: return null
        val base = lastFeatures ?: return null
        val names = m.featureNames
        val iobIdx = names.indexOf("iob_iob")
        if (iobIdx < 0 || iobIdx >= base.size) return null
        val f = base.copyOf()
        val delta = projectedIob - f[iobIdx]
        f[iobIdx] = projectedIob
        fun set(name: String, v: (Double) -> Double) {
            val i = names.indexOf(name)
            if (i in f.indices) f[i] = v(f[i])
        }
        set("iob_iob_lag0") { projectedIob }
        set("iob_bolusiob") { (it + delta).coerceAtLeast(0.0) }
        set("recent_smb_units_60m") { (it + delta).coerceAtLeast(0.0) }
        set("recent_smb_units_60m_lag0") { (it + delta).coerceAtLeast(0.0) }
        set("time_since_last_smb_min") { 0.0 }
        return m.score(f)
    }

    /** Always null here, see the class note. */
    @Suppress("UNUSED_PARAMETER")
    fun predictShadow(features: DoubleArray): Double? = null
}

/** Meal likelihood model of Boost: P(BG peak at least 50 mg/dL above now in the next 90 min). */
class BoostMealModel internal constructor(private val source: LazyBoostModel) {

    constructor(aapsLogger: AAPSLogger) : this(LazyBoostModel("boost/meal_likelihood_model.json", aapsLogger))

    fun isLoaded(): Boolean = source.get() != null

    fun getFeatureNames(): List<String>? = source.get()?.featureNames

    fun predictMealLikelihood(
        cgmMgdl: Double,
        iobTotal: Double,
        iobBasal: Double,
        bgAboveTarget: Double,
        directionNum: Double,
        hour: Int,
        iobActivity: Double,
        insulinReq: Double
    ): Double? {
        val m = source.get() ?: return null
        val features = doubleArrayOf(cgmMgdl, iobTotal, iobBasal, bgAboveTarget, directionNum, hour.toDouble(), iobActivity, insulinReq)
        if (features.size != m.featureNames.size) return null
        return m.score(features)
    }
}
