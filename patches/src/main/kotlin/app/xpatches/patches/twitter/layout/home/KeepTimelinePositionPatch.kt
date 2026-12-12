/*
 * Part of X Patches - https://github.com/Internetservice/x-patches
 * Licensed under the GNU General Public License v3.0.
 */

package app.xpatches.patches.twitter.layout.home

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.fieldAccess
import app.morphe.patcher.methodCall
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.util.setExtensionIsPatchIncluded
import app.xpatches.patches.twitter.misc.featureswitches.featureSwitchesHookPatch
import app.xpatches.patches.twitter.misc.settings.settingsPatch
import app.xpatches.patches.twitter.shared.Constants.COMPATIBILITY_X

private const val TOGGLE_CLASS_DESCRIPTOR = "Lapp/xpatches/extension/twitter/patches/toggles/KeepTimelinePositionPatch;"

private const val RESET_TO_HOME_SCREEN_SWITCH = "android_home_back_reset_to_home_screen_on_app_restart_enabled"

/**
 * Reads the feature switch that makes the app return to its home screen when it is brought
 * back after a while in the background. The switch exists up to 12.37.
 */
internal object ResetToHomeScreenSwitchFingerprint : Fingerprint(
    strings = listOf(RESET_TO_HOME_SCREEN_SWITCH),
)

/**
 * Decides if the app returns to its home screen when it is brought back: since 12.50 it does
 * after five minutes in the background, without a feature switch. Takes the navigation stack.
 */
internal object ResetToHomeScreenFingerprint : Fingerprint(
    returnType = "Z",
    parameters = listOf("Ljava/util/List;"),
    filters = listOf(
        methodCall(definingClass = "Ljava/util/ListIterator;", name = "hasPrevious"),
        methodCall(name = "now", returnType = "Lkotlin/time/Instant;"),
        fieldAccess(definingClass = "Lkotlin/time/DurationUnit;", name = "MINUTES"),
    ),
)

@Suppress("unused")
val keepTimelinePositionPatch = bytecodePatch(
    name = "Keep timeline position",
    description = "Stops the app from jumping back to the top of \"For you\" and refreshing when it is reopened.",
) {
    compatibleWith(COMPATIBILITY_X)

    dependsOn(featureSwitchesHookPatch, settingsPatch)

    execute {
        setExtensionIsPatchIncluded(TOGGLE_CLASS_DESCRIPTOR)

        // Up to 12.37 everything that moves the timeline when the app is reopened is a feature
        // switch, which the extension turns off. Since 12.50 the return to the home screen is not.
        if (ResetToHomeScreenSwitchFingerprint.originalMethodOrNull == null) {
            ResetToHomeScreenFingerprint.method.addInstructionsWithLabels(
                0,
                """
                    invoke-static { }, $TOGGLE_CLASS_DESCRIPTOR->keepPosition()Z
                    move-result v0
                    if-eqz v0, :reset
                    const/4 v0, 0x0
                    return v0
                    :reset
                    nop
                """,
            )
        }
    }
}
