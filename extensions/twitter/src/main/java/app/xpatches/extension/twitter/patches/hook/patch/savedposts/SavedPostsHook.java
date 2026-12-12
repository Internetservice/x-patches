/*
 * Part of X Patches - https://github.com/Internetservice/x-patches
 * Licensed under the GNU General Public License v3.0.
 */

package app.xpatches.extension.twitter.patches.hook.patch.savedposts;

import org.json.JSONObject;

import app.xpatches.extension.twitter.XLog;
import app.xpatches.extension.twitter.patches.hook.json.BaseJsonHook;
import app.xpatches.extension.twitter.patches.hook.json.JsonHookPatch;
import app.xpatches.extension.twitter.patches.savedposts.SavedPosts;
import app.xpatches.extension.twitter.patches.savedposts.SavedPostsPatch;

/**
 * Hands every response to the saved posts: to save the liked and bookmarked posts in it,
 * and to show the saved copy of a post X no longer has.
 */
public final class SavedPostsHook extends BaseJsonHook {
    public static final SavedPostsHook INSTANCE = new SavedPostsHook();

    private SavedPostsHook() {
    }

    @Override
    public void apply(JSONObject json) {
        try {
            SavedPosts posts = SavedPostsPatch.posts();
            if (posts == null) return;
            String operation = JsonHookPatch.currentOperation();
            JSONObject variables = SavedPosts.needsVariables(operation) ? SavedPostsPatch.variables() : null;
            if (posts.onResponse(operation, variables, json)) SavedPostsPatch.replaced();
        } catch (Throwable e) {
            // Never in the way of the response.
            XLog.e("Saved posts failed", e);
        }
    }
}
