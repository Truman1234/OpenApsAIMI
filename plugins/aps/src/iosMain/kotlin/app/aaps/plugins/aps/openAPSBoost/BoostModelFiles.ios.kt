package app.aaps.plugins.aps.openAPSBoost

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.readBytes
import platform.Foundation.NSBundle
import platform.Foundation.NSData
import platform.Foundation.dataWithContentsOfFile

/**
 * iOS: the Xcode build phase copies the model files from `plugins/aps/src/boostModels/boost/` into the
 * app bundle, flat, like the UAM model. So only the file name of [path] is looked up.
 */
@OptIn(ExperimentalForeignApi::class)
internal actual fun readBoostModelText(path: String): String? {
    val fileName = path.substringAfterLast('/')
    val name = fileName.substringBeforeLast('.')
    val type = fileName.substringAfterLast('.', "").ifEmpty { null }
    val filePath = NSBundle.mainBundle.pathForResource(name, type) ?: return null
    val data = NSData.dataWithContentsOfFile(filePath) ?: return null
    return data.bytes?.readBytes(data.length.toInt())?.decodeToString()
}
