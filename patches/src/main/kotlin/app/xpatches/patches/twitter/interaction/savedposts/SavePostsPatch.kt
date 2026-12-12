/*
 * Part of X Patches - https://github.com/Internetservice/x-patches
 * Licensed under the GNU General Public License v3.0.
 */

package app.xpatches.patches.twitter.interaction.savedposts

import app.morphe.patcher.patch.bytecodePatch
import app.morphe.util.setExtensionIsPatchIncluded
import app.xpatches.patches.twitter.misc.hook.json.addJsonHook
import app.xpatches.patches.twitter.misc.hook.json.jsonHook
import app.xpatches.patches.twitter.misc.hook.json.jsonHookPatch
import app.xpatches.patches.twitter.misc.settings.settingsPatch
import app.xpatches.patches.twitter.shared.Constants.COMPATIBILITY_X

private const val EXTENSION_CLASS_DESCRIPTOR = "Lapp/xpatches/extension/twitter/patches/savedposts/SavedPostsPatch;"
private const val HOOK_CLASS_DESCRIPTOR = "Lapp/xpatches/extension/twitter/patches/hook/patch/savedposts/SavedPostsHook;"

/**
 * The posts are read from, and the saved copies written into, the responses of X, and saved
 * media answers the requests the media servers refuse. Both go through the network
 * interceptor the JSON hooks run in, so nothing of the app itself is patched.
 */
@Suppress("unused")
val savePostsPatch = bytecodePatch(
    name = "Save liked and bookmarked posts",
    description = "Keeps a copy of the posts you like or bookmark on your device, with their media, the post they " +
            "quote and the replies you loaded, and shows the copy where X no longer has the post, its media or " +
            "the post it quotes: when it is opened and in your Likes and Bookmarks, marked as a saved copy.",
) {
    compatibleWith(COMPATIBILITY_X)

    dependsOn(jsonHookPatch, settingsPatch)

    execute {
        addJsonHook(jsonHook(HOOK_CLASS_DESCRIPTOR))
        setExtensionIsPatchIncluded(EXTENSION_CLASS_DESCRIPTOR)
    }
}
