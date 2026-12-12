/*
 * Part of X Patches - https://github.com/Internetservice/x-patches
 * Licensed under the GNU General Public License v3.0.
 */

package app.xpatches.extension.twitter.patches.toggles;

import app.xpatches.extension.twitter.settings.Settings;

@SuppressWarnings("unused")
public final class KeepTimelinePositionPatch {
    private KeepTimelinePositionPatch() {
    }

    /**
     * @return If this patch was included during patching. Modified during patching.
     */
    public static boolean isPatchIncluded() {
        return false;
    }

    /**
     * Injection point. Since 12.50 the app returns to its home screen when it is brought back
     * after five minutes in the background, which no feature switch turns off.
     *
     * @return If the app stays where it was left.
     */
    public static boolean keepPosition() {
        return Settings.KEEP_TIMELINE_POSITION.get();
    }
}
