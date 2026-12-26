package app.aaps.pump.danars.ios

import app.aaps.core.keys.interfaces.BooleanPreferenceKey
import app.aaps.core.keys.interfaces.TextRef
import app.aaps.pump.dana.DanaStrings

/**
 * The on/off settings of the Dana RS / Dana-i on an iPhone.
 *
 * `iosMain`, so this is not in the Android preference schema. Dosing on iOS is new and not yet
 * tested on a real pump, so every dosing kind gets its own switch, off by default. With the switch
 * off the command fails and the pump is not touched. It also keeps an iPhone from changing the pump
 * while another phone still runs the loop with the same pump.
 */
enum class DanaRsIosBooleanKey(
    override val key: String,
    override val defaultValue: Boolean,
    override val title: TextRef,
    override val summary: TextRef? = null,
) : BooleanPreferenceKey {

    AllowTempBasal(
        key = "danars_ios_allow_temp_basal",
        defaultValue = false,
        title = DanaStrings.danars_ios_allow_temp_basal_title,
        summary = DanaStrings.danars_ios_allow_temp_basal_summary
    ),
    AllowBolus(
        key = "danars_ios_allow_bolus",
        defaultValue = false,
        title = DanaStrings.danars_ios_allow_bolus_title,
        summary = DanaStrings.danars_ios_allow_bolus_summary
    ),
    AllowProfile(
        key = "danars_ios_allow_profile",
        defaultValue = false,
        title = DanaStrings.danars_ios_allow_profile_title,
        summary = DanaStrings.danars_ios_allow_profile_summary
    )
}
