package app.aaps.core.interfaces.ios

import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ptr
import platform.CoreFoundation.CFDictionaryAddValue
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFDictionaryRef
import platform.CoreFoundation.CFMutableDictionaryRef
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.kCFAllocatorDefault
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.Foundation.CFBridgingRetain

/**
 * A Keychain (`SecItem`) query or attribute set, built as a real `CFDictionary`, and the bridged
 * values it owns.
 *
 * ## Why not a Kotlin `Map`
 *
 * The keys of a SecItem query are the `kSec*` constants, which are `CFStringRef` pointers. A Kotlin
 * `Map` handed to `CFBridgingRetain` boxes them as Kotlin objects on the way in, so iOS cannot parse
 * the query and every call answers `errSecParam` (-50): nothing is ever read or written. This broke
 * the app Keychain until 2026-10-05 (issue 5185), and the Omnipod Dash pod state store until
 * 2026-12-02, which is why the builder lives here and both use it.
 *
 * So the `kSec*` constants and `kCFBooleanTrue` go in untouched with [put] (never Kotlin `true`),
 * and only Kotlin values (strings, `NSData`) are bridged with [putBridged]. [putBridged] hands a
 * value to Core Foundation with a +1 retain and the dictionary retains it too, so [close] gives that
 * first reference back. Without it every call would leak. Always call [close], in a `finally`.
 */
@OptIn(ExperimentalForeignApi::class)
class KeychainQuery {

    private val dict: CFMutableDictionaryRef? = CFDictionaryCreateMutable(
        kCFAllocatorDefault, 0, kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr
    )
    private val bridged = mutableListOf<COpaquePointer?>()

    /** For values that are already Core Foundation objects: the `kSec*` constants, `kCFBooleanTrue`. */
    fun put(key: COpaquePointer?, value: COpaquePointer?) = CFDictionaryAddValue(dict, key, value)

    /** For Kotlin values (strings, `NSData`), which have to cross into Core Foundation first. */
    fun putBridged(key: COpaquePointer?, value: Any) {
        val retained = CFBridgingRetain(value)
        bridged += retained
        CFDictionaryAddValue(dict, key, retained)
    }

    fun dictionary(): CFDictionaryRef? = dict

    fun close() {
        bridged.forEach { CFRelease(it) }
        bridged.clear()
        CFRelease(dict)
    }
}
