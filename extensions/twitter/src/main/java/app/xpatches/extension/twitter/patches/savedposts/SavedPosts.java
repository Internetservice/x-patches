/*
 * Part of X Patches - https://github.com/Internetservice/x-patches
 * Licensed under the GNU General Public License v3.0.
 */

package app.xpatches.extension.twitter.patches.savedposts;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntSupplier;

import app.xpatches.extension.twitter.patches.savedposts.SavedPostStore.Entry;

/**
 * Keeps a copy of the posts the user liked or bookmarked, or of the ones a rule picks among
 * them, with their media and replies, and shows the copy where X no longer has the post.
 * <p>
 * Everything is read from, and written into, the GraphQL responses of X:
 * <ul>
 * <li>Every post says if the user liked or bookmarked it, and liking or bookmarking is a
 * request of its own, so a post is saved as it is seen or when the user acts on it.</li>
 * <li>Opening a post loads it with its replies. That response is saved for a saved post, and
 * takes the place of the response in which X says the post is gone. Most posts are liked
 * without being opened, so {@link #nextReplies(long)} names the posts whose replies the app
 * is to load as if they were opened, a few at a time.</li>
 * <li>The Likes and Bookmarks lists leave out posts that are gone. The order of the lists is
 * remembered, and the saved posts X leaves out are put back where they were.</li>
 * <li>A post X still has can lose its media, or the post it quotes. X says so in the post, and
 * what the copy has of it is put back into the post.</li>
 * </ul>
 * Only depends on the JSON and file APIs, so it runs without the app around it.
 */
public final class SavedPosts {
    public static final String CONVERSATION = "ConversationTimeline";
    public static final String BOOKMARKS = "BookmarksTimelineQuery";
    public static final String LIKES = "UserProfileFavoritesTimelineQuery";
    public static final String LIKE = "FavoriteMutation";
    public static final String UNLIKE = "UnfavoriteMutation";
    public static final String BOOKMARK = "BookmarkAddMutation";
    public static final String UNBOOKMARK = "BookmarkRemoveMutation";
    public static final String UNBOOKMARK_ALL = "BookmarkAllDeleteMutation";

    /**
     * Set on the copy of a post that was put into a response, so it is not taken for a post X sent.
     */
    static final String SAVED_COPY = "xpatches_saved_copy";
    /**
     * The start of the line above a saved copy, see {@link #isSavedCopyLabel(JSONObject)}.
     */
    private static final String LABEL_SUFFIX = "saved copy";

    private static final long REFRESH_INTERVAL = 6 * 60 * 60 * 1000L;
    private static final long MEDIA_RETRY_INTERVAL = 10 * 60 * 1000L;
    private static final long TEMPLATE_INTERVAL = 7 * 24 * 60 * 60 * 1000L;
    /** Between two loads of replies: of a post liked or bookmarked just now, and of older ones. */
    private static final long REPLIES_SPACING_WANTED = 3 * 1000L;
    private static final long REPLIES_SPACING = 30 * 1000L;
    /** How long a load is waited for, how long none is started after one failed, and when a post is tried again. */
    private static final long REPLIES_TIMEOUT = 60 * 1000L;
    private static final long REPLIES_PAUSE = 15 * 60 * 1000L;
    private static final long REPLIES_RETRY = 7 * 24 * 60 * 60 * 1000L;

    /** Which posts are saved: the ones that are liked or bookmarked, either of the two, or both. */
    public static final int RULE_EITHER = 0;
    public static final int RULE_LIKED = 1;
    public static final int RULE_BOOKMARKED = 2;
    public static final int RULE_BOTH = 3;

    /** What {@link #toggleSavedByHand(String)} did. */
    public static final int BY_HAND_FAILED = -1;
    public static final int BY_HAND_REMOVED = 0;
    public static final int BY_HAND_SAVED = 1;
    public static final int BY_HAND_PENDING = 2;
    public static final int BY_HAND_KEPT = 3;

    /** How long what X says about a post is not taken over what the user just did with it. */
    private static final long ACTION_GRACE = 2 * 60 * 1000L;

    /** What X can no longer have of a post it still has. */
    public static final int MEDIA = 1;
    public static final int QUOTE = 2;

    /**
     * How much of a post X sends depends on where the post is: in full, with the post it
     * quotes, as a quoted post, with at most a part of the post it quotes itself, or as that part.
     */
    static final int FULL = 2;
    static final int QUOTED = 1;
    static final int NESTED = 0;
    /** The post a post in full quotes, and the one a quoted post quotes. */
    private static final String QUOTE_KEY = "quotedPostResults";
    private static final String NESTED_QUOTE_KEY = "nestedQuotedPostResults";
    /** The id of the post a post quotes, which a post has wherever it is. */
    private static final String QUOTE_REFERENCE_KEY = "quoted_tweet_results";

    private static final int ALIVE = 0;
    private static final int GONE = 1;
    private static final int UNKNOWN = 2;

    /**
     * A saved post for the list in the settings.
     */
    public static final class Item {
        public final String id;
        public final String name;
        public final String screenName;
        public final String text;
        public final long createdAt;
        public final long savedAt;
        public final boolean liked;
        public final boolean bookmarked;
        /** If X said the post is gone, and if it only left it out of a list. */
        public final boolean deleted;
        public final boolean missing;
        public final boolean replies;
        public final int media;
        /** What X no longer has of the post although it has the post: {@link #MEDIA}, {@link #QUOTE}. */
        public final int lost;
        /** If the post is one the rule saves, or one that is only kept. */
        public final boolean matches;
        /** If the user saved the post with the save button. */
        public final boolean manual;

        Item(Entry entry, boolean matches) {
            this.matches = matches;
            manual = entry.manual;
            id = entry.id;
            name = entry.name;
            screenName = entry.screenName;
            text = entry.text;
            createdAt = entry.createdAt;
            savedAt = entry.savedAt;
            liked = entry.liked;
            bookmarked = entry.bookmarked;
            deleted = entry.deletedAt != 0;
            missing = entry.missing();
            replies = entry.conversation;
            media = entry.media.size();
            lost = entry.lost;
        }
    }

    private final SavedPostStore store;
    private final SavedMedia media;
    private final BooleanSupplier loadReplies;
    private final IntSupplier rule;
    private final BooleanSupplier keepUnmatched;
    /** When the user liked, bookmarked, or took back one of the two, by post. */
    private final Map<String, Long> acted = lru(50);
    /** The posts liked or bookmarked just now, whose replies are loaded ahead of the others. */
    private final Set<String> wanted = new java.util.LinkedHashSet<>();
    /** The post whose replies are being loaded, since when, and when the load before it started. */
    private String loading;
    private long loadingSince;
    private long lastLoad;
    private long repliesPausedUntil;
    /** The id of the account the posts are saved for. */
    private final String account;
    private final Consumer<String> log;

    /** The posts of the latest responses, to save one the moment it is liked or bookmarked. */
    private final Map<String, JSONObject> recentPosts = lru(150);
    /** How much of each of them X sent. */
    private final Map<String, Integer> recentForms = lru(150);
    /** The replies of the posts opened last, to save them if the post is liked afterwards. */
    private final Map<String, JSONObject> recentConversations = lru(6);
    /** When the media of a post was last asked for, to not ask on every sighting. */
    private final Map<String, Long> mediaTried = lru(500);
    /** The posts to show the saved copy of once, although X still has them. */
    private final Set<String> forced = new HashSet<>();
    /**
     * The posts of the response at hand that got back what X no longer has of them, with the
     * line that says so. By the object that holds the post, not by what is in it.
     */
    private final Map<JSONObject, String> repaired = new IdentityHashMap<>();
    /**
     * Where the pages of the Likes and of the Bookmarks ended, by the cursor that loads the
     * page after them.
     */
    private final List<Map<String, PageEnd>> pageEnds = Arrays.asList(SavedPosts.<String, PageEnd>lru(30), SavedPosts.<String, PageEnd>lru(30));

    /**
     * @param directory  Where the posts are saved.
     * @param account    The id of the account whose likes and bookmarks they are.
     * @param saveVideos If videos are saved too, asked for every post.
     * @param loadReplies If the replies of saved posts are loaded without the posts being opened.
     * @param rule       Which posts are saved, one of the RULE constants, asked every time.
     * @param keepUnmatched If the copy of a post the rule no longer saves is kept, not deleted.
     * @param log        Receives what was done, for the log the user can read.
     */
    public SavedPosts(File directory, String account, BooleanSupplier saveVideos, BooleanSupplier loadReplies,
                      IntSupplier rule, BooleanSupplier keepUnmatched, Consumer<String> log) {
        this.rule = rule;
        this.keepUnmatched = keepUnmatched;
        store = new SavedPostStore(directory);
        media = new SavedMedia(new File(directory, "media"), saveVideos);
        this.loadReplies = loadReplies;
        this.account = account;
        this.log = log;
    }

    private static <K, V> Map<K, V> lru(int capacity) {
        return new LinkedHashMap<K, V>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
                return size() > capacity;
            }
        };
    }

    /**
     * @return If the variables of the request are needed to handle the response of the operation.
     */
    public static boolean needsVariables(String operation) {
        return CONVERSATION.equals(operation) || BOOKMARKS.equals(operation) || LIKES.equals(operation)
                || LIKE.equals(operation) || UNLIKE.equals(operation)
                || BOOKMARK.equals(operation) || UNBOOKMARK.equals(operation);
    }

    /**
     * @return If the line above a post is the one that marks a saved copy.
     */
    public static boolean isSavedCopyLabel(JSONObject socialContext) {
        return socialContext != null && socialContext.optString("text").toLowerCase(Locale.US).endsWith(LABEL_SUFFIX);
    }

    // region Responses

    /**
     * Handles a GraphQL response: saves the posts in it and puts saved copies where X left
     * posts out. The response is changed in place.
     *
     * @param operation The name of the operation, such as "ConversationTimeline".
     * @param variables The variables of the request, or null if they are not known.
     * @return If a response in which X had nothing to show was replaced with a saved copy.
     */
    public synchronized boolean onResponse(String operation, JSONObject variables, JSONObject json) {
        if (operation == null || json == null) return false;
        long now = System.currentTimeMillis();
        try {
            if (LIKE.equals(operation) || UNLIKE.equals(operation) || BOOKMARK.equals(operation) || UNBOOKMARK.equals(operation)) {
                onAction(operation, variables, json, now);
                return false;
            }
            if (UNBOOKMARK_ALL.equals(operation)) {
                onBookmarksCleared(json);
                return false;
            }

            repaired.clear();
            collect(json, FULL, now);

            if (CONVERSATION.equals(operation)) {
                return onConversation(variables, json, now);
            }
            boolean failed = json.optJSONArray("errors") != null && json.optJSONArray("errors").length() > 0;
            if (!failed && BOOKMARKS.equals(operation)) {
                onList(false, variables, json, now);
            } else if (!failed && LIKES.equals(operation)) {
                onList(true, variables, json, now);
            }
            return false;
        } catch (Exception e) {
            log.accept("Saved posts failed on " + operation + ": " + e);
            return false;
        } finally {
            repaired.clear();
            store.flush();
        }
    }

    /**
     * Shows a saved copy for a post whose response could not be read at all.
     *
     * @return The response to give the app instead, or null if the post is not saved.
     */
    public synchronized String onUnreadableConversation(JSONObject variables) {
        try {
            String postId = string(variables, "postId");
            if (postId == null || !isFirstPage(variables)) return null;
            Entry entry = store.get(postId);
            if (entry == null) return null;
            JSONObject json = new JSONObject();
            if (!show(entry, json, null, "X did not answer", false, System.currentTimeMillis())) return null;
            return json.toString();
        } catch (Exception e) {
            log.accept("Saved posts failed on an unreadable response: " + e);
            return null;
        } finally {
            store.flush();
        }
    }

    // endregion

    // region Saving

    /**
     * Saves the liked and bookmarked posts of the response and remembers the others.
     */
    private void collect(Object node, int form, long now) throws JSONException {
        if (node instanceof JSONArray) {
            JSONArray array = (JSONArray) node;
            for (int i = 0; i < array.length(); i++) collect(array.opt(i), form, now);
            return;
        }
        if (!(node instanceof JSONObject)) return;
        JSONObject object = (JSONObject) node;
        // A copy this class put in is not a post X sent, and neither is what it quotes.
        if (object.has(SAVED_COPY)) return;

        JSONObject tweet = tweetOf(object.optJSONObject("result"));
        if (isWholePost(tweet)) seen(tweet.optString("rest_id"), object, tweet, form, now);

        Iterator<String> keys = object.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            collect(object.opt(key), key.equals(QUOTE_KEY) ? Math.min(form, QUOTED) : key.equals(NESTED_QUOTE_KEY) ? NESTED : form, now);
        }

        // The line above a post that got back what X no longer has of it.
        JSONObject results = object.optJSONObject("tweet_results");
        String parts = results == null ? null : repaired.get(results);
        if (parts != null) object.put("social_context", label(parts));
    }

    /**
     * @param form How much of the post X sent: {@link #FULL}, {@link #QUOTED} or {@link #NESTED}.
     */
    private void seen(String id, JSONObject results, JSONObject tweet, int form, long now) throws JSONException {
        Integer recent = recentForms.get(id);
        if (recent == null || form >= recent) {
            recentPosts.put(id, results);
            recentForms.put(id, form);
        }

        JSONObject perspective = tweet.optJSONObject("perspective");
        Boolean liked = flag(perspective, "favorited");
        Boolean bookmarked = flag(perspective, "bookmarked");

        Entry entry = store.get(id);
        if (entry == null) {
            if (!matches(Boolean.TRUE.equals(liked), Boolean.TRUE.equals(bookmarked))) return;
            entry = store.getOrCreate(id, now);
            log.accept("Saved post " + id);
        }

        // That a post is no longer liked or bookmarked is only taken from a post in full, which
        // is the one the app shows the buttons of, and not right after the user acted, when X
        // may still send the post as it was before.
        Long actedAt = acted.get(id);
        boolean settled = actedAt == null || now - actedAt > ACTION_GRACE;
        if (liked != null && entry.liked != liked && (liked || form == FULL && settled)) {
            entry.liked = liked;
            if (!liked) unlink(entry, true);
            store.changed();
        }
        if (bookmarked != null && entry.bookmarked != bookmarked && (bookmarked || form == FULL && settled)) {
            entry.bookmarked = bookmarked;
            if (!bookmarked) unlink(entry, false);
            store.changed();
        }
        if (!matches(entry) && !keepUnmatched.getAsBoolean()) {
            remove(entry);
            log.accept("Removed the saved copy of post " + id + ", it is no longer " + ruleText(rule.getAsInt()));
            return;
        }
        // X sent the post, so it has it, whatever it said before and whichever list leaves it out.
        if (entry.deletedAt != 0 || entry.missing()) {
            entry.deletedAt = 0;
            entry.reason = null;
            if (entry.missing()) entry.aliveAt = now;
            store.changed();
        }

        // What X no longer has of the post, and the copy does, goes back into it.
        int lost = 0;
        if (entry.refreshedAt != 0 && lacks(entry, tweet, form)) {
            JSONObject saved = store.readPost(id);
            JSONObject savedTweet = saved == null ? null : tweetOf(saved.optJSONObject("result"));
            boolean[] deleted = {true};
            if (savedTweet != null) lost = repair(tweet, savedTweet, form, deleted);
            if (lost != 0) {
                repaired.put(results, partsLabel(lost, deleted[0]));
                if ((entry.lost & lost) != lost) log.accept("X no longer has " + parts(lost) + " of post " + id + ", shown from the saved copy");
            }
        }
        // A post inside another one says nothing about the post it quotes.
        int known = form >= entry.form ? lost : entry.lost | lost;
        if (known != entry.lost) {
            entry.lost = known;
            store.changed();
        }

        // The copy is not replaced with less of the post: not with the post as it is inside
        // another one, and not with one that lost what could not be put back.
        if (form < entry.form) return;
        if (entry.refreshedAt != 0 && (availableMedia(tweet) < entry.mediaItems || entry.quote && quote(tweet) == null)) return;
        if (form > entry.form || now - entry.refreshedAt > REFRESH_INTERVAL) {
            write(entry, results, tweet, form, now);
        } else if (!entry.mediaComplete) {
            saveMedia(entry, results, now);
        }
    }

    /**
     * @return If X sent the post without something the copy has: media it says is not
     * available, or the post it quotes. Looks at the post only, not at the copy.
     */
    private static boolean lacks(Entry entry, JSONObject tweet, int form) {
        if (lacksMedia(tweet, entry.mediaItems)) return true;
        if (form < FULL || !entry.quote) return false;
        JSONObject quoted = tweetOf(object(tweet, QUOTE_KEY, "result"));
        return quoted == null ? quoteGone(tweet) : lacksMedia(quoted, entry.quoteMediaItems);
    }

    /**
     * @return If a post that X sent in full, and that is known to quote a post, came without
     * it: X says the quoted post is gone, or left it out, as it leaves out what is empty.
     * Not if only the post in full is missing while X still names a post that is there,
     * which is a post sent with less than usual.
     */
    private static boolean quoteGone(JSONObject tweet) {
        for (String key : new String[]{QUOTE_KEY, QUOTE_REFERENCE_KEY}) {
            JSONObject result = object(tweet, key, "result");
            if (result != null && !isGone(result)) return false;
        }
        return true;
    }

    private static boolean lacksMedia(JSONObject tweet, int saved) {
        if (saved == 0 || !tweet.has("media_entities")) return false;
        JSONArray media = tweet.optJSONArray("media_entities");
        if (media == null || media.length() < saved) return true;
        for (int i = 0; i < media.length(); i++) {
            if (!available(media.optJSONObject(i))) return true;
        }
        return false;
    }

    /**
     * @return If the result X sent in place of a post says the post is gone.
     */
    private static boolean isGone(JSONObject result) {
        String type = result.optString("__typename");
        return type.equals("TweetTombstone") || type.equals("TweetUnavailable");
    }

    /**
     * @return If the photo or video of a post is one X has: it does not say otherwise, and
     * sent where the file is.
     */
    private static boolean available(JSONObject entity) {
        JSONObject result = object(entity, "media_results", "result");
        if (result == null) return false;
        if ("Unavailable".equalsIgnoreCase(string(result.optJSONObject("media_availability_v2"), "status"))) return false;
        JSONObject info = result.optJSONObject("media_info");
        if (info == null) return false;
        if (info.has("variants")) {
            JSONArray variants = info.optJSONArray("variants");
            return variants != null && variants.length() > 0;
        }
        return string(info, "original_img_url") != null;
    }

    private static int availableMedia(JSONObject tweet) {
        JSONArray media = tweet == null ? null : tweet.optJSONArray("media_entities");
        int count = 0;
        for (int i = 0; media != null && i < media.length(); i++) {
            if (available(media.optJSONObject(i))) count++;
        }
        return count;
    }

    /**
     * @return If the file of the photo, or of a quality of the video, is saved.
     */
    private boolean isSaved(JSONObject entity) {
        JSONObject info = object(entity, "media_results", "result", "media_info");
        if (info == null) return false;
        JSONArray variants = info.optJSONArray("variants");
        if (variants != null) return media.savedVariant(variants) != null;
        return media.find(string(info, "original_img_url")) != null;
    }

    private static String mediaId(JSONObject entity) {
        String id = string(entity, "id_str");
        if (id == null) id = string(object(entity, "media_results", "result"), "media_id");
        return id == null ? string(entity.optJSONObject("media_results"), "id") : id;
    }

    /**
     * @return What holds the post the post quotes, if it is there with its content, or null.
     */
    private static JSONObject quote(JSONObject tweet) {
        JSONObject quote = tweet.optJSONObject(QUOTE_KEY);
        return quote != null && isWholePost(tweetOf(quote.optJSONObject("result"))) ? quote : null;
    }

    /**
     * Puts back into a post X sent what X no longer has of it and the copy does: the media it
     * says is not available, as far as the files are saved, and the post it quotes.
     *
     * @param deleted Set to false if X said something else than that the part was deleted.
     * @return What was put back: {@link #MEDIA}, {@link #QUOTE}, both or 0.
     */
    private int repair(JSONObject tweet, JSONObject saved, int form, boolean[] deleted) throws JSONException {
        int lost = repairMedia(tweet, saved, deleted) ? MEDIA : 0;
        JSONObject savedQuote = quote(saved);
        if (form < FULL || savedQuote == null) return lost;

        JSONObject quoted = tweetOf(object(tweet, QUOTE_KEY, "result"));
        if (quoted != null) {
            // X has the quoted post, which may have lost its media.
            JSONObject savedQuoted = tweetOf(savedQuote.optJSONObject("result"));
            if (quoted.optString("rest_id").equals(savedQuoted.optString("rest_id")) && repairMedia(quoted, savedQuoted, deleted)) lost |= MEDIA;
        } else if (quoteGone(tweet)) {
            for (String key : new String[]{QUOTE_KEY, QUOTE_REFERENCE_KEY}) {
                JSONObject result = object(tweet, key, "result");
                if (result != null && !saysDeleted(tombstoneText(result))) deleted[0] = false;
            }
            JSONObject copy = new JSONObject(savedQuote.toString());
            // Not a post X sent, for the next look at the response.
            copy.put(SAVED_COPY, true);
            media.keepSavedVariants(copy);
            tweet.put(QUOTE_KEY, copy);
            lost |= QUOTE;
        }
        return lost;
    }

    private boolean repairMedia(JSONObject tweet, JSONObject saved, boolean[] deleted) throws JSONException {
        JSONArray savedMedia = saved.optJSONArray("media_entities");
        if (savedMedia == null || savedMedia.length() == 0 || !tweet.has("media_entities")) return false;
        JSONArray sent = tweet.optJSONArray("media_entities");
        Map<String, JSONObject> sentById = new LinkedHashMap<>();
        for (int i = 0; sent != null && i < sent.length(); i++) {
            JSONObject entity = sent.optJSONObject(i);
            if (entity != null) sentById.put(String.valueOf(mediaId(entity)), entity);
        }

        JSONArray merged = new JSONArray();
        boolean restored = false;
        for (int i = 0; i < savedMedia.length(); i++) {
            JSONObject savedEntity = savedMedia.optJSONObject(i);
            if (savedEntity == null) continue;
            JSONObject entity = sentById.remove(String.valueOf(mediaId(savedEntity)));
            if (entity != null && available(entity)) {
                merged.put(entity);
            } else if (available(savedEntity) && isSaved(savedEntity)) {
                String reason = entity == null ? null : string(object(entity, "media_results", "result", "media_availability_v2"), "reason");
                if (reason != null && !reason.equalsIgnoreCase("Deleted")) deleted[0] = false;
                JSONObject copy = new JSONObject(savedEntity.toString());
                media.keepSavedVariants(copy);
                merged.put(copy);
                restored = true;
            } else if (entity != null) {
                merged.put(entity);
            }
        }
        for (JSONObject entity : sentById.values()) merged.put(entity);
        if (restored) tweet.put("media_entities", merged);
        return restored;
    }

    private static String parts(int lost) {
        return lost == MEDIA ? "the media" : lost == QUOTE ? "the quoted post" : "the media and the quoted post";
    }

    /**
     * @return The line above a post that got back what X no longer has of it.
     */
    private static String partsLabel(int lost, boolean deleted) {
        String what = lost == MEDIA ? "Media" : lost == QUOTE ? "Quoted post" : "Media and quoted post";
        return what + (deleted ? " deleted · " : " unavailable · ") + LABEL_SUFFIX;
    }

    private static String partsNotice(Entry entry, int lost) {
        String saved = "the copy saved on your device";
        if (entry.savedAt > 0) saved += " on " + java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(new java.util.Date(entry.savedAt));
        return "X no longer has " + parts(lost) + " of this post. It is shown from " + saved + ".";
    }

    private void write(Entry entry, JSONObject results, JSONObject tweet, int form, long now) {
        try {
            store.writePost(entry.id, results.toString());
        } catch (Exception e) {
            log.accept("Could not save post " + entry.id + ": " + e);
            return;
        }
        entry.refreshedAt = now;
        describe(entry, tweet, form);
        store.changed();
        saveMedia(entry, results, now);

        // The replies may have been loaded before the post was liked.
        JSONObject conversation = recentConversations.get(entry.id);
        if (conversation != null && !entry.conversation) writeConversation(entry, conversation);
    }

    private static void describe(Entry entry, JSONObject tweet, int form) {
        entry.form = form;
        entry.mediaItems = availableMedia(tweet);
        JSONObject quote = quote(tweet);
        entry.quote = quote != null;
        entry.quoteMediaItems = quote == null ? 0 : availableMedia(tweetOf(quote.optJSONObject("result")));
        JSONObject details = tweet.optJSONObject("details");
        if (details != null) {
            String text = details.optString("full_text");
            entry.text = text.length() > 300 ? text.substring(0, 300) : text;
            entry.createdAt = details.optLong("created_at_ms", entry.createdAt);
        }
        JSONObject user = object(tweet, "core", "user_results", "result", "core");
        if (user != null) {
            entry.name = user.optString("name", entry.name);
            entry.screenName = user.optString("screen_name", entry.screenName);
        }
    }

    private void saveMedia(Entry entry, JSONObject results, long now) {
        Long tried = mediaTried.get(entry.id);
        if (tried != null && now - tried < MEDIA_RETRY_INTERVAL) return;
        mediaTried.put(entry.id, now);

        List<SavedMedia.Download> downloads = media.downloads(results);
        List<String> names = new ArrayList<>();
        for (SavedMedia.Download download : downloads) names.add(download.name);
        if (!entry.media.equals(names)) {
            // Files the copy no longer names, such as the picture an author had before.
            List<String> unused = new ArrayList<>(entry.media);
            unused.removeAll(names);
            entry.media.clear();
            entry.media.addAll(names);
            release(unused);
            store.changed();
        }
        media.download(downloads, complete -> {
            synchronized (SavedPosts.this) {
                if (entry.mediaComplete == complete) return;
                entry.mediaComplete = complete;
                store.changed();
                store.flush();
            }
        });
    }

    /**
     * The user liked, bookmarked, or took back one of the two.
     */
    private void onAction(String operation, JSONObject variables, JSONObject json, long now) throws JSONException {
        String id = string(variables, "tweet_id");
        if (id == null) {
            log.accept("Saved posts could not read the post of " + operation);
            return;
        }
        JSONArray errors = json.optJSONArray("errors");
        if (errors != null && errors.length() > 0 && json.isNull("data")) return;

        boolean likes = LIKE.equals(operation) || UNLIKE.equals(operation);
        boolean added = LIKE.equals(operation) || BOOKMARK.equals(operation);
        Entry entry = store.get(id);
        acted.put(id, now);

        if (!added) {
            if (entry == null) return;
            if (likes) entry.liked = false; else entry.bookmarked = false;
            unlink(entry, likes);
            store.changed();
            if (matches(entry)) return;
            if (keepUnmatched.getAsBoolean()) {
                log.accept("Kept the saved copy of post " + id + ", which is no longer " + ruleText(rule.getAsInt()));
            } else {
                remove(entry);
                log.accept("Removed the saved copy of post " + id + ", it is no longer " + ruleText(rule.getAsInt()));
            }
            return;
        }

        JSONObject results = recentPosts.get(id);
        JSONObject tweet = results == null ? null : tweetOf(results.optJSONObject("result"));
        boolean created = entry == null;
        if (created) {
            // What the post is besides what the user just made it, as far as X said.
            JSONObject before = tweet == null ? null : tweet.optJSONObject("perspective");
            boolean liked = likes || Boolean.TRUE.equals(flag(before, "favorited"));
            boolean bookmarked = !likes || Boolean.TRUE.equals(flag(before, "bookmarked"));
            if (!matches(liked, bookmarked)) return;
            entry = store.getOrCreate(id, now);
            entry.liked = liked;
            entry.bookmarked = bookmarked;
        } else if (likes) {
            entry.liked = true;
        } else {
            entry.bookmarked = true;
        }
        store.changed();
        if (!entry.conversation && matches(entry)) wanted.add(id);

        if (tweet == null) {
            if (created) log.accept("Post " + id + " is saved once X sends it again");
            return;
        }
        // The copy is of a post the user liked or bookmarked.
        JSONObject perspective = tweet.optJSONObject("perspective");
        if (perspective != null) perspective.put(likes ? "favorited" : "bookmarked", true);
        if (created || entry.refreshedAt == 0) {
            Integer form = recentForms.get(id);
            write(entry, results, tweet, form == null ? NESTED : form, now);
            log.accept("Saved post " + id);
        }
    }

    /**
     * The user cleared the bookmarks.
     */
    private void onBookmarksCleared(JSONObject json) {
        JSONArray errors = json.optJSONArray("errors");
        if (errors != null && errors.length() > 0) return;
        int removed = 0;
        boolean keep = keepUnmatched.getAsBoolean();
        for (Entry entry : new ArrayList<>(store.all())) {
            if (!entry.bookmarked) continue;
            entry.bookmarked = false;
            if (!keep && !matches(entry)) {
                remove(entry);
                removed++;
            }
        }
        for (Entry entry : store.all()) entry.bookmarkMissing = 0;
        store.order(false).clear();
        store.changed();
        log.accept("The bookmarks were cleared, removed the saved copies of " + removed + " posts");
    }

    /**
     * Takes the post out of the order of a list.
     */
    private void unlink(Entry entry, boolean likes) {
        store.order(likes).remove(entry.id);
        if (likes) entry.likeMissing = 0; else entry.bookmarkMissing = 0;
        store.changed();
    }

    /**
     * Deletes the media files that no saved post names any more.
     */
    private void release(List<String> names) {
        if (names.isEmpty()) return;
        Set<String> used = new HashSet<>();
        for (Entry other : store.all()) used.addAll(other.media);
        List<String> unused = new ArrayList<>(names);
        unused.removeAll(used);
        media.delete(unused);
    }

    private void remove(Entry entry) {
        unlink(entry, true);
        unlink(entry, false);
        List<String> names = new ArrayList<>(entry.media);
        entry.media.clear();
        release(names);
        store.remove(entry.id);
    }

    // endregion

    // region Opening a post

    private boolean onConversation(JSONObject variables, JSONObject json, long now) throws JSONException {
        String postId = string(variables, "postId");
        if (postId == null) return false;
        JSONObject data = json.optJSONObject("data");
        JSONArray instructions = data == null ? null : findArray(data, "instructions");
        Entry entry = store.get(postId);

        if (!isFirstPage(variables)) {
            addReplies(postId, entry, instructions);
            return false;
        }
        if (postId.equals(loading)) loading = null;

        JSONObject focal = focalSlot(instructions, postId);
        JSONObject focalResults = focal == null ? null : focal.optJSONObject("tweet_results");
        // Already replaced, the interceptor runs once per client the response passes through.
        if (focalResults != null && focalResults.has(SAVED_COPY)) return false;

        String[] reason = new String[1];
        int state = state(focalResults, focal != null, instructions, json, reason);

        if (state == ALIVE) {
            if (entry != null && forced.remove(postId)) {
                return show(entry, json, focal, null, true, now);
            }
            recentConversations.put(postId, data);
            if (entry != null) {
                writeConversation(entry, withSavedReplies(entry, data));
                JSONArray entries = entriesOf(instructions);
                log.accept("Saved the replies of post " + postId + ", " + (entries == null ? 0 : entries.length() - 1) + " threads");
            }
            keepConversationTemplate(data, postId, now);
            // After the replies are saved, the row is not a part of them.
            String parts = focalResults == null ? null : repaired.get(focalResults);
            if (parts != null && entry != null) addNotice(instructions, entry, parts, partsNotice(entry, entry.lost));
            return false;
        }
        if (state == GONE && entry != null) {
            forced.remove(postId);
            return show(entry, json, focal, reason[0], false, now);
        }
        if (entry != null) log.accept("Post " + postId + " is saved, but X answered neither with it nor that it is gone");
        return false;
    }

    /**
     * @return The state of the post the conversation is about, with what X said about it.
     */
    private static int state(JSONObject focalResults, boolean hasSlot, JSONArray instructions, JSONObject json, String[] reason) {
        if (hasSlot) {
            JSONObject result = focalResults == null ? null : focalResults.optJSONObject("result");
            if (isWholePost(tweetOf(result))) return ALIVE;
            String type = result == null ? "" : result.optString("__typename");
            if (result == null || type.equals("TweetTombstone") || type.equals("TweetUnavailable")) {
                // What X answers for a post that is deleted: its entry without the post.
                reason[0] = result == null ? "X has no such post" : tombstoneText(result);
                return GONE;
            }
            return UNKNOWN;
        }

        JSONArray errors = json.optJSONArray("errors");
        String message = errors != null && errors.length() > 0 && errors.optJSONObject(0) != null
                ? errors.optJSONObject(0).optString("message") : null;
        if (hasPosts(instructions)) return UNKNOWN;
        if (message == null) {
            // An answer without the post and without anything else.
            reason[0] = "X has no such post";
            return GONE;
        }
        reason[0] = message;
        // Only an answer about the post itself says it is gone, not one about the request.
        String lower = message.toLowerCase(Locale.US);
        boolean aboutPost = lower.contains("no status") || lower.contains("not found") || lower.contains("missing")
                || lower.contains("delet") || lower.contains("suspend") || lower.contains("unavailable")
                || lower.contains("does not exist") || lower.contains("doesn't exist") || lower.contains("not authorized");
        return aboutPost ? GONE : UNKNOWN;
    }

    private static String tombstoneText(JSONObject result) {
        String message = result.isNull("message") ? null : result.optString("message", null);
        if (message != null && !message.isEmpty()) return message;
        JSONObject text = object(result, "tombstone", "text");
        String tombstone = text == null ? null : text.optString("text", null);
        return tombstone == null || tombstone.isEmpty() ? "X has no such post" : tombstone;
    }

    /**
     * Puts the saved copy of the post into the response.
     *
     * @param focal  The slot in which X says the post is gone, or null if it sent none.
     * @param reason What X said, or null if the copy is shown on request.
     * @param asked  If the user asked for the copy, so the post is not taken for gone.
     * @return If the copy is in the response now.
     */
    private boolean show(Entry entry, JSONObject json, JSONObject focal, String reason, boolean asked, long now) throws JSONException {
        JSONObject saved = store.readPost(entry.id);
        if (saved == null) {
            log.accept("Post " + entry.id + " is gone, and was liked or bookmarked before a copy could be saved");
            return false;
        }
        if (!asked) {
            if (entry.deletedAt == 0) entry.deletedAt = now;
            entry.reason = reason;
            store.changed();
        }
        JSONObject label = label(entry, asked);

        // The post with the replies that were loaded for it.
        JSONObject conversation = entry.conversation ? store.readConversation(entry.id) : null;
        JSONArray instructions = conversation == null ? null : findArray(conversation, "instructions");
        JSONObject savedFocal = focalSlot(instructions, entry.id);
        if (savedFocal != null && savedFocal.optJSONObject("tweet_results") != null) {
            removeCursors(instructions);
            dress(savedFocal, savedFocal.optJSONObject("tweet_results"), label);
            addNotice(instructions, entry, asked);
            json.put("data", conversation);
            json.remove("errors");
            log.accept("Showing the saved copy of post " + entry.id + " with its replies" + because(reason));
            return true;
        }

        // The post alone, in the slot X sent for it.
        if (focal != null) {
            focal.put("tweet_results", saved);
            dress(focal, saved, label);
            addNotice(findArray(json.optJSONObject("data"), "instructions"), entry, asked);
            json.remove("errors");
            log.accept("Showing the saved copy of post " + entry.id + because(reason));
            return true;
        }

        // The post alone, in the entry of another post that was opened before.
        JSONObject template = store.readTemplate("conversation");
        JSONObject templateFocal = template == null ? null : firstPostEntry(findArray(template, "instructions"));
        if (templateFocal == null) {
            log.accept("Post " + entry.id + " is gone, its copy can be shown once any other post was opened");
            return false;
        }
        templateFocal.put("entry_id", "tweet-" + entry.id);
        JSONObject slot = slot(templateFocal);
        slot.put("tweet_results", saved);
        dress(slot, saved, label);
        addNotice(findArray(template, "instructions"), entry, asked);
        json.put("data", template);
        json.remove("errors");
        log.accept("Showing the saved copy of post " + entry.id + because(reason));
        return true;
    }

    /**
     * Puts a row above the post that says it is a saved copy. The post view does not show the
     * line above a post that the lists show, so the notice is an entry of its own there.
     */
    private void addNotice(JSONArray instructions, Entry entry, boolean asked) throws JSONException {
        addNotice(instructions, entry, label(entry, asked).optString("text"), noticeText(entry, asked));
    }

    private void addNotice(JSONArray instructions, Entry entry, String text, String subtext) throws JSONException {
        JSONObject focal = focalEntry(instructions, entry.id);
        if (focal == null) return;
        String noticeId = "xpatches-saved-copy-" + entry.id;
        for (int i = 0; i < instructions.length(); i++) {
            JSONObject instruction = instructions.optJSONObject(i);
            JSONArray entries = instruction == null ? null : instruction.optJSONArray("entries");
            int index = entries == null ? -1 : indexOf(entries, "tweet-" + entry.id);
            if (index < 0 || indexOf(entries, noticeId) >= 0) continue;

            // The row is an entry like the one of the post, with a label where the post is.
            JSONObject notice = new JSONObject(focal.toString());
            JSONObject label = new JSONObject();
            label.put("__typename", "TimelineLabel");
            label.put("text", text);
            label.put("subtext", subtext);
            label.put("clickUrl", JSONObject.NULL);
            notice.getJSONObject("content").put("content", label);
            notice.put("entry_id", noticeId);
            long sort = asLong(focal.opt("sort_index")) + 1;
            notice.put("sort_index", focal.opt("sort_index") instanceof String ? String.valueOf(sort) : (Object) sort);

            JSONArray replaced = new JSONArray();
            for (int j = 0; j < entries.length(); j++) {
                if (j == index) replaced.put(notice);
                replaced.put(entries.opt(j));
            }
            instruction.put("entries", replaced);
            return;
        }
    }

    private static String noticeText(Entry entry, boolean asked) {
        String saved = "This is the copy saved on your device";
        if (entry.savedAt > 0) saved += " on " + java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(new java.util.Date(entry.savedAt));
        if (asked) return saved + ".";
        return "X no longer has this post. " + saved + ".";
    }

    private static String because(String reason) {
        return reason == null ? "" : ", X said: " + reason;
    }

    /**
     * Marks the copy and the entry it is shown in.
     */
    private void dress(JSONObject slot, JSONObject savedResults, JSONObject label) throws JSONException {
        savedResults.put(SAVED_COPY, true);
        media.keepSavedVariants(savedResults);
        slot.put("social_context", label);
        if (slot.has("promoted_metadata")) slot.put("promoted_metadata", JSONObject.NULL);
        if (slot.has("preroll_metadata")) slot.put("preroll_metadata", JSONObject.NULL);
    }

    /**
     * @return The line above the copy, in the form X puts "Pinned" above a post.
     */
    private static JSONObject label(Entry entry, boolean asked) throws JSONException {
        String text;
        if (asked) {
            text = "Saved copy";
        } else if (entry.deletedAt != 0 && saysDeleted(entry.reason)) {
            text = "Deleted · saved copy";
        } else {
            text = "Unavailable · saved copy";
        }
        return label(text);
    }

    private static JSONObject label(String text) throws JSONException {
        JSONObject label = new JSONObject();
        label.put("__typename", "TimelineGeneralContext");
        label.put("context_image_urls", JSONObject.NULL);
        label.put("text", text);
        label.put("context_type", "TextOnly");
        label.put("landing_url", JSONObject.NULL);
        return label;
    }

    /**
     * @return If what X said means the post is deleted, rather than hidden from the user, as
     * posts of suspended or protected accounts are.
     */
    private static boolean saysDeleted(String reason) {
        if (reason == null) return true;
        String lower = reason.toLowerCase(Locale.US);
        return !(lower.contains("suspend") || lower.contains("protect") || lower.contains("withheld")
                || lower.contains("authorized") || lower.matches("(?s).*\\bage\\b.*") || lower.contains("limit"));
    }

    private void writeConversation(Entry entry, JSONObject data) {
        try {
            store.writeConversation(entry.id, data.toString());
            if (!entry.conversation) {
                entry.conversation = true;
                store.changed();
            }
        } catch (Exception e) {
            log.accept("Could not save the replies of post " + entry.id + ": " + e);
        }
    }

    /**
     * @return The replies to save for a post that was opened again: the ones X sent now, and
     * the ones saved before that are not among them, which were loaded further down or are
     * gone since.
     */
    private JSONObject withSavedReplies(Entry entry, JSONObject data) {
        if (!entry.conversation) return data;
        try {
            JSONObject before = store.readConversation(entry.id);
            JSONArray saved = before == null ? null : entriesOf(findArray(before, "instructions"));
            if (saved == null) return data;
            JSONObject merged = new JSONObject(data.toString());
            JSONArray entries = entriesOf(findArray(merged, "instructions"));
            if (entries == null) return data;

            for (int i = 0; i < saved.length(); i++) {
                JSONObject savedEntry = saved.optJSONObject(i);
                JSONObject content = savedEntry == null ? null : savedEntry.optJSONObject("content");
                if (content == null || isCursor(content) || savedEntry.optString("entry_id").startsWith("xpatches-")) continue;
                int at = indexOf(entries, savedEntry.optString("entry_id"));
                if (at < 0) {
                    entries.put(savedEntry);
                    continue;
                }
                // A thread that is in both, with the replies of it that were loaded before.
                JSONArray savedItems = content.optJSONArray("items");
                JSONArray items = object(entries.optJSONObject(at), "content") == null ? null : object(entries.optJSONObject(at), "content").optJSONArray("items");
                for (int j = 0; items != null && savedItems != null && j < savedItems.length(); j++) {
                    JSONObject item = savedItems.optJSONObject(j);
                    if (item == null || isCursor(object(item, "item", "content"))) continue;
                    if (indexOf(items, item.optString("entry_id")) < 0) items.put(item);
                }
            }
            return merged;
        } catch (Exception e) {
            return data;
        }
    }

    /**
     * Names the post whose replies the app is to load now, as it does when a post is opened:
     * a post liked or bookmarked just now, or else the newest saved post that has no replies.
     * One at a time and with a pause in between, longer for the posts nobody asked for. The
     * replies arrive like those of an opened post, see {@link #onResponse}.
     *
     * @return The id of the post, or null if none is to be loaded now.
     */
    public synchronized String nextReplies(long now) {
        if (!loadReplies.getAsBoolean() || now < repliesPausedUntil) return null;
        if (loading != null && now - loadingSince < REPLIES_TIMEOUT) return null;
        loading = null;
        if (now - lastLoad < (wanted.isEmpty() ? REPLIES_SPACING : REPLIES_SPACING_WANTED)) return null;

        Entry next = null;
        for (Iterator<String> iterator = wanted.iterator(); iterator.hasNext() && next == null; ) {
            Entry entry = store.get(iterator.next());
            iterator.remove();
            if (entry != null && !entry.conversation && !entry.unavailable()) next = entry;
        }
        if (next == null) {
            for (Entry entry : store.all()) {
                // A post without a copy yet is saved when X lists it, but one saved by hand is in no list.
                if (entry.conversation || entry.refreshedAt == 0 && !entry.manual || entry.unavailable() || !matches(entry)) continue;
                if (entry.repliesTriedAt != 0 && now - entry.repliesTriedAt < REPLIES_RETRY) continue;
                if (next == null || entry.savedAt > next.savedAt) next = entry;
            }
        }
        if (next == null) return null;

        next.repliesTriedAt = now;
        store.changed();
        store.flush();
        loading = next.id;
        loadingSince = now;
        lastLoad = now;
        return next.id;
    }

    /**
     * The replies of the post could not be loaded. Nothing is loaded for a while, as the
     * reason may be that X has enough of the requests.
     */
    public synchronized void repliesFailed(String id, String reason, long now) {
        if (id.equals(loading)) loading = null;
        repliesPausedUntil = now + REPLIES_PAUSE;
        Entry entry = store.get(id);
        if (entry != null) {
            entry.repliesTriedAt = 0;
            store.changed();
            store.flush();
        }
        log.accept("Could not load the replies of post " + id + ": " + reason);
    }

    /**
     * Adds the replies of a further page to the ones kept for the post.
     */
    private void addReplies(String postId, Entry entry, JSONArray page) throws JSONException {
        if (page == null) return;
        JSONObject conversation = recentConversations.get(postId);
        if (conversation == null && entry != null && entry.conversation) {
            conversation = store.readConversation(postId);
            if (conversation != null) recentConversations.put(postId, conversation);
        }
        JSONArray entries = conversation == null ? null : entriesOf(findArray(conversation, "instructions"));
        if (entries == null) return;

        boolean added = false;
        for (int i = 0; i < page.length(); i++) {
            JSONObject instruction = page.optJSONObject(i);
            if (instruction == null) continue;

            JSONArray more = instruction.optJSONArray("entries");
            for (int j = 0; more != null && j < more.length(); j++) {
                JSONObject entryJson = more.optJSONObject(j);
                if (entryJson == null || isCursor(entryJson.optJSONObject("content"))) continue;
                if (indexOf(entries, entryJson.optString("entry_id")) < 0) {
                    entries.put(entryJson);
                    added = true;
                }
            }

            // More replies of a thread that is already there.
            JSONArray moduleItems = instruction.optJSONArray("module_items");
            int module = moduleItems == null ? -1 : indexOf(entries, instruction.optString("module_entry_id"));
            JSONArray items = module < 0 ? null : object(entries.optJSONObject(module), "content").optJSONArray("items");
            for (int j = 0; items != null && j < moduleItems.length(); j++) {
                JSONObject moduleItem = moduleItems.optJSONObject(j);
                if (moduleItem == null || isCursor(object(moduleItem, "item", "content"))) continue;
                if (indexOf(items, moduleItem.optString("entry_id")) < 0) {
                    items.put(moduleItem);
                    added = true;
                }
            }
        }
        if (added && entry != null) writeConversation(entry, conversation);
    }

    /**
     * Keeps the entry of an opened post, to show a saved post in when X sends nothing for it.
     */
    private void keepConversationTemplate(JSONObject data, String postId, long now) {
        long age = store.templateAge("conversation", now);
        if (age >= 0 && age < TEMPLATE_INTERVAL) return;
        try {
            JSONObject copy = new JSONObject(data.toString());
            JSONArray instructions = findArray(copy, "instructions");
            JSONObject focal = focalEntry(instructions, postId);
            if (focal == null) return;
            for (int i = 0; i < instructions.length(); i++) {
                JSONObject instruction = instructions.optJSONObject(i);
                if (instruction == null || instruction.optJSONArray("entries") == null) continue;
                JSONArray only = new JSONArray();
                only.put(focal);
                instruction.put("entries", only);
                focal = null;
                break;
            }
            if (focal == null) store.writeTemplate("conversation", copy.toString());
        } catch (Exception ignored) {
        }
    }

    // endregion

    // region Likes and Bookmarks

    /**
     * Where a page of a list ended.
     */
    private static final class PageEnd {
        /** The last post of the list so far, null if it has none. */
        final String last;
        /** The lowest sort index of a post of the list so far, 0 if it has none. */
        final long lowest;
        /** By how much the sort indices of the pages that follow are lowered, see {@link #place}. */
        final long lowered;
        /** If this was the end of the list, and what the order had left was put back. */
        final boolean ended;
        /** If every post of the list so far is new to the order. */
        final boolean fresh;

        PageEnd(String last, long lowest, long lowered, boolean ended, boolean fresh) {
            this.last = last;
            this.lowest = lowest;
            this.lowered = lowered;
            this.ended = ended;
            this.fresh = fresh;
        }
    }

    /** The page starts the list. */
    private static final int TOP = -1;
    /** What the page follows is not known. */
    private static final int NOWHERE = -2;
    /**
     * How many posts X is taken to have left out below the last post that is known on a page.
     * With more than these in the order, they are taken to be on the pages that follow.
     */
    private static final int MAX_LEFT_OUT = 10;

    /**
     * Notes the order of the list, and puts the saved posts X left out back where they were.
     * <p>
     * A page has its posts from the top of the list down, and the app shows them by their
     * sort index, highest first. The Bookmarks give a post an index that stays, with room
     * around it. The Likes count down by one from post to post, and from a new start every
     * time the list is loaded. Both end with a page that has no posts.
     */
    private void onList(boolean likes, JSONObject variables, JSONObject json, long now) throws JSONException {
        if (likes) {
            // Likes are listed for every user, the ones to complete are those of the account.
            String user = string(variables, "rest_id");
            if (user == null || !user.equals(account)) return;
        }
        JSONObject data = json.optJSONObject("data");
        JSONArray instructions = data == null ? null : findArray(data, "instructions");
        JSONObject addEntries = null;
        for (int i = 0; instructions != null && i < instructions.length() && addEntries == null; i++) {
            JSONObject instruction = instructions.optJSONObject(i);
            if (instruction != null && instruction.optJSONArray("entries") != null) addEntries = instruction;
        }
        if (addEntries == null) return;
        JSONArray entries = addEntries.optJSONArray("entries");

        List<JSONObject> rows = new ArrayList<>();
        List<JSONObject> postRows = new ArrayList<>();
        JSONObject bottom = null;
        for (int i = 0; i < entries.length(); i++) {
            JSONObject row = entries.optJSONObject(i);
            if (row == null) continue;
            rows.add(row);
            if (isBottomCursor(row)) bottom = row;
            JSONObject results = results(row);
            if (results == null) continue;
            // A copy is only in a page that was handled before.
            if (results.has(SAVED_COPY)) return;
            postRows.add(row);
        }

        String cursor = string(variables, "cursor");
        Map<String, PageEnd> ends = pageEnds.get(likes ? 0 : 1);
        PageEnd previous = cursor == null ? null : ends.get(cursor);
        long lowered = previous == null ? 0 : previous.lowered;
        long lowest = previous == null ? 0 : previous.lowest;
        String last = previous == null ? null : previous.last;
        boolean ended = previous != null && previous.ended;
        boolean fresh = cursor == null || previous != null && previous.fresh;
        if (lowered != 0) {
            for (JSONObject row : rows) setSort(row, sort(row) - lowered);
        }

        List<String> page = new ArrayList<>();
        Map<String, JSONObject> present = new HashMap<>();
        JSONObject template = null;
        int shown = 0;
        for (JSONObject row : postRows) {
            JSONObject slot = slot(row);
            JSONObject results = slot.optJSONObject("tweet_results");
            String id = results.optString("rest_id");
            if (id.isEmpty()) id = row.optString("entry_id").replace("tweet-", "");
            page.add(id);
            present.put(id, row);

            Entry saved = store.get(id);
            if (tweetOf(results.optJSONObject("result")) != null) {
                if (template == null) template = row;
            } else {
                // X lists the post, but as one it no longer has.
                JSONObject post = saved == null ? null : store.readPost(id);
                if (post != null) {
                    if (saved.deletedAt == 0) {
                        saved.deletedAt = now;
                        store.changed();
                    }
                    slot.put("tweet_results", post);
                    dress(slot, post, label(saved, false));
                    shown++;
                }
            }
            if (saved != null && (likes ? saved.likeMissing : saved.bookmarkMissing) != 0) {
                if (likes) saved.likeMissing = 0; else saved.bookmarkMissing = 0;
                store.changed();
            }
        }
        if (template != null) {
            long age = store.templateAge("entry", now);
            if (age < 0 || age > TEMPLATE_INTERVAL) {
                try {
                    store.writeTemplate("entry", template.toString());
                } catch (Exception ignored) {
                }
            }
        }

        // The part of the order the page is about. What is in it and not on the page, X left out.
        List<String> order = store.order(likes);
        int[] window = null;
        if (!page.isEmpty()) {
            int anchor = cursor == null ? TOP : last == null ? NOWHERE : order.indexOf(last);
            window = merge(order, page, anchor < 0 && cursor != null ? NOWHERE : anchor, fresh);
            fresh = window != null && window[2] != 0;
            last = page.get(page.size() - 1);
            ended = false;
            if (window != null && bottom == null) {
                // Nothing loads a next page, so this is the end of the list.
                window[1] = order.size() - 1;
                ended = true;
            }
        } else if (!ended && (cursor == null || previous != null)) {
            // The list ends with a page without posts: the order has nothing but what X left out.
            int from = last == null ? (cursor == null ? 0 : -1) : order.indexOf(last) + 1;
            if (from >= 0 && (last == null || from > 0)) window = new int[]{from, order.size() - 1, 0};
            ended = true;
        }

        // The rows from the top of the list down, which is not the order X sends them in.
        List<JSONObject> display = new ArrayList<>(rows);
        Collections.sort(display, (one, other) -> Long.compare(sort(other), sort(one)));
        // The sort index of the next copy at the end of a list whose last page has no posts.
        long next = lowest != 0 ? lowest - 1 : bottom != null ? sort(bottom) : 0;
        String templateText = template == null ? null : template.toString();
        JSONObject top = null;
        for (JSONObject row : display) {
            if (top == null && present.containsValue(row)) top = row;
        }
        JSONObject above = null;
        for (int i = window == null ? 0 : window[0]; window != null && i <= window[1] && i < order.size(); i++) {
            String id = order.get(i);
            JSONObject row = present.get(id);
            if (row != null) {
                above = row;
                continue;
            }
            Entry saved = store.get(id);
            if (saved == null || !(likes ? saved.liked : saved.bookmarked)) {
                // Neither liked nor bookmarked any more: it has no place in the list.
                order.remove(i--);
                window[1]--;
                store.changed();
                continue;
            }
            JSONObject post = store.readPost(id);
            if (post == null) continue;
            if (templateText == null) {
                JSONObject stored = store.readTemplate("entry");
                if (stored == null) break;
                templateText = stored.toString();
            }
            if ((likes ? saved.likeMissing : saved.bookmarkMissing) == 0) {
                if (likes) saved.likeMissing = now; else saved.bookmarkMissing = now;
                store.changed();
            }
            JSONObject copy = new JSONObject(templateText);
            copy.put("entry_id", "tweet-" + id);
            JSONObject slot = slot(copy);
            slot.put("tweet_results", post);
            // X may have the post and only not list it, as it did when it last sent it.
            dress(slot, post, label(saved, !saved.unavailable()));

            if (page.isEmpty()) {
                if (next == 0) break;
                setSort(copy, next--);
                rows.add(bottom == null ? rows.size() : rows.indexOf(bottom), copy);
            } else {
                // Below the post it followed, or above the first one of the page.
                lowered += place(display, above != null ? display.indexOf(above) + 1 : display.indexOf(top), copy);
                rows.add(above != null ? rows.indexOf(above) + 1 : rows.indexOf(top), copy);
            }
            above = copy;
            shown++;
        }
        if (page.isEmpty()) {
            if (above != null) {
                lowest = sort(above);
                if (bottom != null && sort(bottom) >= lowest) setSort(bottom, lowest - 1);
            }
        } else {
            for (JSONObject row : display) {
                if (slot(row) != null) lowest = sort(row);
            }
        }

        String nextCursor = bottom == null ? null : string(bottom.optJSONObject("content"), "value");
        if (nextCursor != null) ends.put(nextCursor, new PageEnd(last, lowest, lowered, ended, fresh));

        String name = likes ? "Likes" : "Bookmarks";
        if (!page.isEmpty()) {
            log.accept(name + " page with " + page.size() + " posts" + (cursor == null ? ", the first" : "") + (ended ? ", the last" : "")
                    + ", " + shown + " saved copies shown");
        } else if (window != null) {
            log.accept("The end of the " + name + ", " + shown + " saved copies shown");
        }
        if (shown == 0) return;

        JSONArray replaced = new JSONArray();
        for (JSONObject row : rows) replaced.put(row);
        addEntries.put("entries", replaced);
    }

    /**
     * Brings the order of a list in line with a page of it: the posts of the page follow each
     * other in the order as they do on the page, and what the order has between them stays
     * where it is.
     *
     * @param anchor The index in the order of the post the page follows, {@link #TOP} or
     *               {@link #NOWHERE}.
     * @param fresh  If every post of the list above the page is new to the order.
     * @return The first and the last index of the part of the order the page is about, and 1
     * if every post of the list so far is new to the order, else 0. Null if nothing says
     * where the page belongs.
     */
    private int[] merge(List<String> order, List<String> page, int anchor, boolean fresh) {
        int count = page.size();
        int[] index = new int[count];
        for (int i = 0; i < count; i++) index[i] = order.indexOf(page.get(i));

        // The posts that already follow each other in the order stay where they are: the
        // longest run of rising indices. The others are new in the list, or moved in it.
        int[] run = new int[count];
        int[] before = new int[count];
        int best = -1;
        for (int i = 0; i < count; i++) {
            if (index[i] < 0 || index[i] <= anchor) continue;
            run[i] = 1;
            before[i] = -1;
            for (int j = 0; j < i; j++) {
                if (run[j] > 0 && index[j] < index[i] && run[j] + 1 > run[i]) {
                    run[i] = run[j] + 1;
                    before[i] = j;
                }
            }
            if (best < 0 || run[i] > run[best]) best = i;
        }
        if (best < 0 && anchor == NOWHERE) return null;
        boolean[] stays = new boolean[count];
        for (int i = best; i >= 0; i = before[i]) stays[i] = true;

        boolean changed = false;
        for (int i = 0; i < count; i++) {
            if (stays[i] || index[i] < 0) continue;
            int at = order.indexOf(page.get(i));
            order.remove(at);
            if (anchor >= 0 && at <= anchor) anchor--;
            changed = true;
        }

        // The index of the entry of the order the next post of the page comes after.
        int position = anchor;
        if (anchor == NOWHERE) {
            // The posts ahead of the first one that stays go right above it.
            fresh = false;
            for (int i = 0; i < count; i++) {
                if (!stays[i]) continue;
                position = order.indexOf(page.get(i)) - 1;
                break;
            }
        }
        int first = position + 1;
        for (int i = 0; i < count; i++) {
            if (stays[i]) {
                position = order.indexOf(page.get(i));
                fresh = false;
                continue;
            }
            // A post that is new to the order follows the post before it. Past the last post
            // that stays, the page is further down the list than the order goes, unless the
            // list only had new posts so far, which are the ones liked or bookmarked last:
            // what the order has left there, X left out, and comes first.
            if (!fresh && i > best && order.size() - 1 - position <= MAX_LEFT_OUT) position = order.size() - 1;
            order.add(++position, page.get(i));
            changed = true;
        }
        if (changed) store.changed();
        return new int[]{first, position, fresh ? 1 : 0};
    }

    /**
     * Puts a copy into the rows of a page, which are sorted from the top of the list down,
     * with a sort index between the ones around it. Where these leave no room, as in the
     * Likes, the copy takes the index of the row below it, and that row and all below it
     * move down by one, as the pages that follow have to.
     *
     * @return By how much the rows below moved down.
     */
    private static int place(List<JSONObject> display, int at, JSONObject copy) throws JSONException {
        if (at >= display.size()) {
            if (!display.isEmpty()) setSort(copy, sort(display.get(display.size() - 1)) - 1);
            display.add(copy);
            return 0;
        }
        long below = sort(display.get(at));
        long above = at > 0 ? sort(display.get(at - 1)) : below;
        if (above - below > 1) {
            setSort(copy, below + (above - below) / 2);
            display.add(at, copy);
            return 0;
        }
        for (int i = at; i < display.size(); i++) setSort(display.get(i), sort(display.get(i)) - 1);
        setSort(copy, below);
        display.add(at, copy);
        return 1;
    }

    private static long sort(JSONObject row) {
        return asLong(row.opt("sort_index"));
    }

    /**
     * Sets the sort index of the row, as text or as a number, whichever it is.
     */
    private static void setSort(JSONObject row, long sort) throws JSONException {
        row.put("sort_index", row.opt("sort_index") instanceof String ? String.valueOf(sort) : (Object) sort);
    }

    private static boolean isBottomCursor(JSONObject entry) {
        JSONObject content = entry.optJSONObject("content");
        return isCursor(content) && "Bottom".equals(content.optString("cursor_type"));
    }

    // endregion

    // region The saved posts, for the settings

    public synchronized List<Item> list() {
        List<Item> items = new ArrayList<>();
        for (Entry entry : store.all()) {
            // Liked before a copy could be made.
            if (entry.refreshedAt != 0) items.add(new Item(entry, matches(entry)));
        }
        return items;
    }

    public synchronized int count() {
        return list().size();
    }

    private boolean matches(boolean liked, boolean bookmarked) {
        return matches(rule.getAsInt(), liked, bookmarked);
    }

    /**
     * @return If the saved post is one to save: by the rule, or because the user saved it by hand.
     */
    private boolean matches(Entry entry) {
        return entry.manual || matches(entry.liked, entry.bookmarked);
    }

    /**
     * @return If the user saved the post with the save button.
     */
    public synchronized boolean isSavedByHand(String id) {
        Entry entry = store.get(id);
        return entry != null && entry.manual;
    }

    /**
     * Saves a post the user asked to save without liking or bookmarking it, or takes that back.
     * The copy is made from the post as X sent it last, which is the one on the screen. A post
     * X did not send lately, such as one the app shows from an earlier run, is saved once X
     * sends it: with its replies, which are asked for right away, or when it is opened.
     *
     * @return {@link #BY_HAND_SAVED} if the post has a copy now, {@link #BY_HAND_PENDING} if
     * the copy is made once X sends the post, {@link #BY_HAND_REMOVED} if the copy was deleted,
     * {@link #BY_HAND_KEPT} if the post is no longer saved by hand and its copy stays as it is
     * one of the posts that are saved, {@link #BY_HAND_FAILED} if the post could not be saved.
     */
    public synchronized int toggleSavedByHand(String id) {
        long now = System.currentTimeMillis();
        try {
            Entry entry = store.get(id);
            if (entry != null && entry.manual) {
                entry.manual = false;
                store.changed();
                if (matches(entry)) {
                    log.accept("Post " + id + " is no longer saved by hand, and stays saved as " + ruleText(rule.getAsInt()));
                    return BY_HAND_KEPT;
                }
                remove(entry);
                log.accept("Removed the saved copy of post " + id + ", it is no longer saved by hand");
                return BY_HAND_REMOVED;
            }

            JSONObject results = recentPosts.get(id);
            JSONObject tweet = results == null ? null : tweetOf(results.optJSONObject("result"));
            if (entry == null) {
                entry = store.getOrCreate(id, now);
                JSONObject perspective = tweet == null ? null : tweet.optJSONObject("perspective");
                entry.liked = Boolean.TRUE.equals(flag(perspective, "favorited"));
                entry.bookmarked = Boolean.TRUE.equals(flag(perspective, "bookmarked"));
            }
            entry.manual = true;
            store.changed();
            if (entry.refreshedAt == 0 && tweet != null) {
                Integer form = recentForms.get(id);
                write(entry, results, tweet, form == null ? NESTED : form, now);
            }
            if (!entry.conversation) wanted.add(id);
            if (entry.refreshedAt == 0) {
                log.accept("Post " + id + " is saved by hand once X sends it again");
                return BY_HAND_PENDING;
            }
            log.accept("Saved post " + id + " by hand");
            return BY_HAND_SAVED;
        } catch (Exception e) {
            log.accept("Could not save post " + id + " by hand: " + e);
            return BY_HAND_FAILED;
        } finally {
            store.flush();
        }
    }

    /**
     * @return If the rule saves a post that is liked, bookmarked, both or neither.
     */
    public static boolean matches(int rule, boolean liked, boolean bookmarked) {
        switch (rule) {
            case RULE_LIKED:
                return liked;
            case RULE_BOOKMARKED:
                return bookmarked;
            case RULE_BOTH:
                return liked && bookmarked;
            default:
                return liked || bookmarked;
        }
    }

    private static String ruleText(int rule) {
        switch (rule) {
            case RULE_LIKED:
                return "liked";
            case RULE_BOOKMARKED:
                return "bookmarked";
            case RULE_BOTH:
                return "liked and bookmarked";
            default:
                return "liked or bookmarked";
        }
    }

    /**
     * @return How many saved posts the rule would not save, and how many of those X no longer has.
     */
    public synchronized int[] unmatched(int rule) {
        int[] counts = new int[2];
        for (Entry entry : store.all()) {
            if (entry.manual || matches(rule, entry.liked, entry.bookmarked)) continue;
            counts[0]++;
            if (entry.unavailable()) counts[1]++;
        }
        return counts;
    }

    /**
     * Deletes the copies of the posts the rule in force does not save.
     *
     * @return How many were deleted.
     */
    public synchronized int deleteUnmatched() {
        int deleted = 0;
        for (Entry entry : new ArrayList<>(store.all())) {
            if (matches(entry)) continue;
            remove(entry);
            deleted++;
        }
        store.flush();
        if (deleted > 0) log.accept("Removed the saved copies of " + deleted + " posts that are not " + ruleText(rule.getAsInt()));
        return deleted;
    }

    /**
     * @return The bytes the saved posts and their media take.
     */
    public synchronized long size() {
        return store.size() + media.size();
    }

    public synchronized void delete(String id) {
        Entry entry = store.get(id);
        if (entry != null) remove(entry);
        store.flush();
    }

    public synchronized void deleteAll() {
        for (Entry entry : new ArrayList<>(store.all())) remove(entry);
        store.flush();
    }

    /**
     * Shows the saved copy the next time the post is opened, although X still has it.
     */
    public synchronized void showCopyOnce(String id) {
        forced.add(id);
    }

    /**
     * @return The saved file for the media at the address, or null.
     */
    public File mediaFile(String url) {
        return media.find(url);
    }

    // endregion

    // region The responses of X

    /**
     * @return The post of a result: the result itself, or the post a result with a notice wraps.
     */
    private static JSONObject tweetOf(JSONObject result) {
        if (result == null) return null;
        String type = result.optString("__typename");
        if (type.equals("Tweet")) return result;
        if (type.equals("TweetWithVisibilityResults")) return result.optJSONObject("tweet");
        return null;
    }

    /**
     * @return If the post is one with its content, not the reference to a quoted post.
     */
    private static boolean isWholePost(JSONObject tweet) {
        return tweet != null && !tweet.optString("rest_id").isEmpty() && tweet.optJSONObject("details") != null;
    }

    private static Boolean flag(JSONObject object, String key) {
        if (object == null || object.isNull(key)) return null;
        Object value = object.opt(key);
        return value instanceof Boolean ? (Boolean) value : null;
    }

    private static String string(JSONObject object, String key) {
        if (object == null || object.isNull(key)) return null;
        String value = object.optString(key, null);
        return value == null || value.isEmpty() ? null : value;
    }

    private static boolean isFirstPage(JSONObject variables) {
        return string(variables, "cursor") == null;
    }

    private static JSONObject object(JSONObject object, String... path) {
        for (String key : path) {
            if (object == null) return null;
            object = object.optJSONObject(key);
        }
        return object;
    }

    private static boolean isCursor(JSONObject content) {
        return content != null && "TimelineTimelineCursor".equals(content.optString("__typename"));
    }

    /**
     * @return The whole number, read without the rounding the JSON API applies to numbers
     * that are written as text, which the sort indices of X are too big for. 0 if it is none.
     */
    private static long asLong(Object value) {
        if (value instanceof Number) return ((Number) value).longValue();
        if (value instanceof String) {
            try {
                return Long.parseLong((String) value);
            } catch (NumberFormatException ignored) {
            }
        }
        return 0;
    }

    /**
     * @return The slot of a timeline entry or of an item of a thread: what holds the post and
     * the line above it. Null if the entry shows something else.
     */
    private static JSONObject slot(JSONObject entry) {
        if (entry == null) return null;
        JSONObject holder = entry.optJSONObject("content");
        if (holder == null) holder = entry.optJSONObject("item");
        JSONObject slot = holder == null ? null : holder.optJSONObject("content");
        return slot != null && slot.has("tweet_results") ? slot : null;
    }

    private static JSONObject results(JSONObject entry) {
        JSONObject slot = slot(entry);
        return slot == null ? null : slot.optJSONObject("tweet_results");
    }

    /**
     * @return The entries of the first instruction that adds entries, or null.
     */
    private static JSONArray entriesOf(JSONArray instructions) {
        for (int i = 0; instructions != null && i < instructions.length(); i++) {
            JSONObject instruction = instructions.optJSONObject(i);
            JSONArray entries = instruction == null ? null : instruction.optJSONArray("entries");
            if (entries != null) return entries;
        }
        return null;
    }

    /**
     * @return The entry of the post the conversation is about, or null if it has none of its own.
     */
    private static JSONObject focalEntry(JSONArray instructions, String postId) {
        JSONArray entries = entriesOf(instructions);
        for (int i = 0; entries != null && i < entries.length(); i++) {
            JSONObject entry = entries.optJSONObject(i);
            if (entry != null && entry.optString("entry_id").equals("tweet-" + postId) && slot(entry) != null) return entry;
        }
        return null;
    }

    /**
     * @return The slot of the post the conversation is about: the one of its own entry, or
     * the one holding the post, which may be an item of a thread. Null if there is none.
     */
    private static JSONObject focalSlot(JSONArray instructions, String postId) {
        JSONObject entry = focalEntry(instructions, postId);
        if (entry != null) return slot(entry);

        for (int i = 0; instructions != null && i < instructions.length(); i++) {
            JSONObject instruction = instructions.optJSONObject(i);
            JSONArray entries = instruction == null ? null : instruction.optJSONArray("entries");
            for (int j = 0; entries != null && j < entries.length(); j++) {
                JSONObject candidate = entries.optJSONObject(j);
                if (holds(slot(candidate), postId)) return slot(candidate);
                JSONArray items = candidate == null ? null : object(candidate, "content") == null ? null
                        : object(candidate, "content").optJSONArray("items");
                for (int k = 0; items != null && k < items.length(); k++) {
                    if (holds(slot(items.optJSONObject(k)), postId)) return slot(items.optJSONObject(k));
                }
            }
        }
        return null;
    }

    private static boolean holds(JSONObject slot, String postId) {
        JSONObject results = slot == null ? null : slot.optJSONObject("tweet_results");
        return results != null && postId.equals(results.optString("rest_id"));
    }

    private static JSONObject firstPostEntry(JSONArray instructions) {
        JSONArray entries = entriesOf(instructions);
        for (int i = 0; entries != null && i < entries.length(); i++) {
            if (slot(entries.optJSONObject(i)) != null) return entries.optJSONObject(i);
        }
        return null;
    }

    private static boolean hasPosts(JSONArray instructions) {
        for (int i = 0; instructions != null && i < instructions.length(); i++) {
            JSONObject instruction = instructions.optJSONObject(i);
            JSONArray entries = instruction == null ? null : instruction.optJSONArray("entries");
            for (int j = 0; entries != null && j < entries.length(); j++) {
                JSONObject entry = entries.optJSONObject(j);
                if (entry == null || isCursor(entry.optJSONObject("content"))) continue;
                return true;
            }
        }
        return false;
    }

    private static int indexOf(JSONArray entries, String entryId) {
        for (int i = 0; i < entries.length(); i++) {
            JSONObject entry = entries.optJSONObject(i);
            if (entry != null && entry.optString("entry_id").equals(entryId)) return i;
        }
        return -1;
    }

    /**
     * Removes what loads more replies: there is nothing to load for a post that is gone.
     */
    private static void removeCursors(JSONArray instructions) throws JSONException {
        for (int i = 0; instructions != null && i < instructions.length(); i++) {
            JSONObject instruction = instructions.optJSONObject(i);
            JSONArray entries = instruction == null ? null : instruction.optJSONArray("entries");
            if (entries == null) continue;
            JSONArray kept = new JSONArray();
            for (int j = 0; j < entries.length(); j++) {
                JSONObject entry = entries.optJSONObject(j);
                JSONObject content = entry == null ? null : entry.optJSONObject("content");
                if (entry == null || isCursor(content)) continue;
                JSONArray items = content == null ? null : content.optJSONArray("items");
                if (items != null) {
                    JSONArray keptItems = new JSONArray();
                    for (int k = 0; k < items.length(); k++) {
                        JSONObject moduleItem = items.optJSONObject(k);
                        if (moduleItem != null && !isCursor(object(moduleItem, "item", "content"))) keptItems.put(moduleItem);
                    }
                    content.put("items", keptItems);
                }
                kept.put(entry);
            }
            instruction.put("entries", kept);
        }
    }

    /**
     * @return The first array with the key at or below the object, or null.
     */
    private static JSONArray findArray(JSONObject json, String key) {
        if (json == null) return null;
        JSONArray array = json.optJSONArray(key);
        if (array != null) return array;
        Iterator<String> keys = json.keys();
        while (keys.hasNext()) {
            Object child = json.opt(keys.next());
            if (child instanceof JSONObject) {
                JSONArray found = findArray((JSONObject) child, key);
                if (found != null) return found;
            }
        }
        return null;
    }

    // endregion
}
